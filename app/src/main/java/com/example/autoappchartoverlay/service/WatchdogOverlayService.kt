package com.example.autoappchartoverlay.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.view.Display
import android.view.WindowManager
import com.example.autoappchartoverlay.ai.GeminiBiasClient
import com.example.autoappchartoverlay.ai.SecureStore
import com.example.autoappchartoverlay.analysis.LocalFrameAnalyzer
import com.example.autoappchartoverlay.analysis.Risk
import com.example.autoappchartoverlay.analysis.ScreenReader
import com.example.autoappchartoverlay.analysis.SignalRecord
import com.example.autoappchartoverlay.overlay.AreaSelector
import com.example.autoappchartoverlay.overlay.ArrowOverlayController
import com.example.autoappchartoverlay.overlay.CandleMarker
import com.example.autoappchartoverlay.overlay.Signal
import com.example.autoappchartoverlay.position.ExitPopup
import com.example.autoappchartoverlay.ErrorLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class WatchdogOverlayService : Service() {

    companion object {
        const val ACTION_START = "com.example.autoappchartoverlay.START"
        const val ACTION_STOP = "com.example.autoappchartoverlay.STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_TARGET = "target_package"
        private const val CHANNEL = "watchdog"
        private const val NOTIFICATION_ID = 41
        private const val POLL_MS = 350L
        /** Latest on-screen pattern, used by the market report. */
        @Volatile var lastPattern: String = ""
        @Volatile var running = false
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var overlay: ArrowOverlayController
    private lateinit var client: GeminiBiasClient
    private lateinit var store: SecureStore
    private lateinit var marker: CandleMarker
    private lateinit var selector: AreaSelector

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var latestFrame: Bitmap? = null
    private var watchJob: Job? = null
    private var aiJob: Job? = null

    private var target = ""
    private var foreground: String? = null
    private var lastQuery = 0L
    private var active = false
    private var aiHoldUntil = 0L
    private val screenReader = ScreenReader()
    private val exitPopup by lazy { ExitPopup(this) }
    private val record by lazy { SignalRecord(this) }
    private var lastRead = 0L
    private var axisTop: Int? = null
    private var lastError = ""
    private var autoFrame: Int? = null
    private var leverage: Int? = null
    private var leverageSeen = 0L
    private var amount: Double? = null
    private val minutes get() = autoFrame ?: store.timeframe
    private var width = 0
    private var height = 0

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopSelf()
        }

        override fun onCapturedContentResize(newWidth: Int, newHeight: Int) {
            resizeCapture(newWidth, newHeight)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        ErrorLog.install(this)
        store = SecureStore(this)
        client = GeminiBiasClient({ store.apiKey }, { store.model }, { store.lessons })
        marker = CandleMarker(this)
        selector = AreaSelector(this)
        overlay = ArrowOverlayController(this) { requestAiBias() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_START) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (projection != null) return START_NOT_STICKY

        startInForeground()

        val code = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        target = intent.getStringExtra(EXTRA_TARGET).orEmpty()
        if (code != Activity.RESULT_OK || data == null || target.isEmpty()) {
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            val manager = getSystemService(MediaProjectionManager::class.java)
            val mp = manager.getMediaProjection(code, data) ?: error("No projection")
            projection = mp
            // Android 14+: callback must be registered before createVirtualDisplay.
            mp.registerCallback(projectionCallback, handler)
            createCapture(mp)
            startWatchdog()
            // Exit alerts keep running even when another app is in front.
            scope.launch {
                while (isActive) {
                    try {
                        exitPopup.run()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        ErrorLog.add(this@WatchdogOverlayService, "exit popup", e)
                        delay(2000L)
                    }
                }
            }
        } catch (e: Exception) {
            ErrorLog.add(this, "start", e)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startInForeground() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Chart overlay", NotificationManager.IMPORTANCE_LOW)
        )
        val stop = PendingIntent.getService(
            this, 0,
            Intent(this, WatchdogOverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("Chart overlay chal raha hai")
            .setContentText("Target app khulne par capture hoga")
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun screenSize(): Point {
        val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val size = Point()
        if (Build.VERSION.SDK_INT >= 30) {
            val context = createDisplayContext(display)
                .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
            val bounds = context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
            size.set(bounds.width(), bounds.height())
        } else {
            @Suppress("DEPRECATION")
            display.getRealSize(size)
        }
        return size
    }

    private fun newReader(w: Int, h: Int) = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)

    private fun createCapture(mp: MediaProjection) {
        val size = screenSize()
        width = size.x
        height = size.y
        val imageReader = newReader(width, height)
        reader = imageReader
        // Only one VirtualDisplay per projection; pause by detaching the surface.
        virtualDisplay = mp.createVirtualDisplay(
            "chart-capture", width, height, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, null, null, handler
        )
    }

    private fun resizeCapture(w: Int, h: Int) {
        val display = virtualDisplay ?: return
        if (w <= 0 || h <= 0 || (w == width && h == height)) return
        width = w
        height = h
        val old = reader
        val next = newReader(w, h)
        reader = next
        display.resize(w, h, resources.displayMetrics.densityDpi)
        display.surface = if (active) next.surface else null
        old?.close()
        latestFrame = null
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val size = screenSize()
        resizeCapture(size.x, size.y)
    }

    private fun startWatchdog() {
        lastQuery = System.currentTimeMillis() - 60_000L
        watchJob = scope.launch {
            var failures = 0
            while (isActive) {
                try {
                    updateForeground()
                    val interactive = getSystemService(PowerManager::class.java).isInteractive
                    setActive(interactive && foreground == target)
                    if (active) analyzeLatest()
                    failures = 0
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ErrorLog.add(this@WatchdogOverlayService, "watch", e)
                    // Self-heal: drop cached state and start fresh instead of crashing.
                    latestFrame = null
                    lastRead = 0L
                    autoFrame = null
                    lastError = "${e.javaClass.simpleName}: ${e.message}".take(90)
                    overlay.showMessage("ERROR: $lastError")
                    if (++failures >= 3) {
                        marker.hide()
                        overlay.showMessage("ERROR: $lastError\nKhud theek karne ki koshish...")
                        delay(3000L)
                    }
                }
                delay(POLL_MS)
            }
        }
    }

    private fun updateForeground() {
        val manager = getSystemService(UsageStatsManager::class.java)
        val now = System.currentTimeMillis()
        val events = manager.queryEvents(lastQuery - 2000, now)
        val event = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            // MOVE_TO_FOREGROUND has the same value as ACTIVITY_RESUMED.
            @Suppress("DEPRECATION")
            if (event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                foreground = event.packageName
            }
        }
        lastQuery = now
    }

    private fun setActive(value: Boolean) {
        if (value == active) return
        active = value
        if (value) {
            virtualDisplay?.surface = reader?.surface
            overlay.show()
            overlay.update(Signal.NEUTRAL, "Reading...")
        } else {
            aiJob?.cancel()
            virtualDisplay?.surface = null
            drain()
            latestFrame = null
            aiHoldUntil = 0L
            autoFrame = null
            record.drop()
            leverage = null
            amount = null
            axisTop = null
            selector.close()
            marker.hide()
            overlay.hide()
        }
    }

    private fun drain() {
        try {
            reader?.acquireLatestImage()?.close()
        } catch (e: IllegalStateException) {
            // Reader already closed or busy.
        }
    }

    private suspend fun analyzeLatest() {
        val image = try {
            reader?.acquireLatestImage()
        } catch (e: IllegalStateException) {
            null
        }
        // A static screen produces no new image; keep the previous frame.
        if (image != null) {
            latestFrame = image.use { toBitmap(it) }
        }
        val frame = latestFrame ?: return
        if (selector.isOpen) return
        val mask = overlay.bounds()
        if (System.currentTimeMillis() - lastRead > 1000L) {
            lastRead = System.currentTimeMillis()
            val info = screenReader.read(frame, mask)
            // Keep the last reading while the label is scrolled out of view.
            info.timeframeMinutes?.let { autoFrame = it }
            info.leverage?.let {
                leverage = it
                leverageSeen = lastRead
            }
            // An old value may be wrong after the user changes it, so it expires quickly.
            if (lastRead - leverageSeen > 5000L) leverage = null
            amount = info.amount
            axisTop = info.axisTop
        }
        val area = liveChartArea()
        if (area == null) {
            marker.hide()
            overlay.update(Signal.NEUTRAL, "ERROR: chart ki time line nahi dikh rahi\nChart poora screen par rakho")
            return
        }
        overlay.keepClearOf(area)
        val result = withContext(Dispatchers.Default) { LocalFrameAnalyzer.analyze(frame, area, mask) }
        if (!active || selector.isOpen) return
        val setup = result.setup?.let { it.copy(demoted = record.demoted(it.name)) }
        record.observe(setup, result.candles, minutes)
        marker.show(setup, area.bottom)
        lastPattern = setup?.let { "${it.name} (${if (it.up) "UP" else "DOWN"}), ${minutes}m chart" }.orEmpty()
        if (result.signal == Signal.PROTECTED) {
            aiHoldUntil = 0L
            overlay.update(Signal.PROTECTED, result.label)
        } else if (System.currentTimeMillis() > aiHoldUntil && aiJob?.isActive != true) {
            val history = setup?.let {
                if (it.total == 0) "\nScreen par pehle nahi bana" else "\nPehle ${it.total} me ${it.hits} sahi"
            }.orEmpty()
            val live = setup?.let {
                val (hits, total) = record.score(it.name)
                if (total == 0) "" else "\nLive record: $total me $hits sahi"
            }.orEmpty()
            val risks = Risk.check(result.candles, setup, leverage)
            val warning = if (risks.isEmpty()) "" else "\n⚠ RISKY: " + risks.take(3).joinToString("\n• ")
            // A pattern that mostly failed on this screen is labelled weak.
            val weak = setup?.weak == true
            // Weak evidence is grey, so it never looks like a confident green or red call.
            val signal = when {
                weak -> Signal.NEUTRAL
                risks.size >= 2 -> Signal.PROTECTED
                else -> result.signal
            }
            val side = setup?.let { (if (weak) "KAMZOR, signal nahi: " else if (it.up) "UP " else "DOWN ") }.orEmpty()
            val trend = when {
                "GIR" in result.live -> "▼ GIR raha"
                "CHADH" in result.live -> "▲ CHADH raha"
                else -> "↔ side me"
            }
            val brief = setup?.let {
                if (weak) "kamzor" else (if (it.up) "UP " else "DOWN ") + "${it.hits}/${it.total}"
            } ?: "pattern nahi"
            val left = countdown().substringAfter("close: ")
            val lever = leverage?.let { "${it}x" } ?: "lev ?"
            val summary = "$trend · $brief\n${minutes}m $left · $lever" + if (risks.isEmpty()) "" else "  ⚠${risks.size}"
            val detail = "$side${result.label}\n${result.live}\n${countdown()}$history$live$warning" +
                if (leverage == null) "\nLeverage nahi padh paya, khud dekhein" else ""
            // What the typed order stands to lose, shown before anything else.
            val money = amount
            val times = leverage
            val stake = if (money != null && times != null && money >= 100) {
                "⛔ ₹${money.toLong()} x ${times}x: 1% ulta = ₹${(money * times / 100).toLong()} loss" +
                    "\n~${100 / times}% ulta = poora paisa khatam\n"
            } else ""
            overlay.update(signal, stake + summary, stake + detail)
        }
    }

    /** Time left until the current candle closes. */
    private fun countdown(): String {
        val period = minutes * 60L
        val left = period - (System.currentTimeMillis() / 1000L) % period
        val source = if (autoFrame != null) "auto" else "manual"
        return "%dm (%s) close: %d:%02d".format(minutes, source, left / 60, left % 60)
    }

    /** Found from the screen itself: everything between the toolbar and the time labels. */
    private fun liveChartArea(): Rect? {
        val bottom = axisTop
        // Charts of 4 hours and more label dates, so fall back to the saved box there.
        if (bottom == null) return if (minutes >= 240) chartArea() else null
        val top = (height * 0.2f).toInt()
        return if (bottom - top < 100) null else Rect((width * 0.02f).toInt(), top, (width * 0.87f).toInt(), bottom)
    }

    private fun chartArea(): Rect {
        val saved = store.chartArea.split(",").mapNotNull { it.toFloatOrNull() }
        val f = if (saved.size == 4) saved else listOf(0.02f, 0.25f, 0.86f, 0.45f)
        return Rect(
            (f[0] * width).toInt(), (f[1] * height).toInt(),
            (f[2] * width).toInt(), (f[3] * height).toInt()
        )
    }

    private fun openSelector() {
        if (!active) return
        marker.hide()
        selector.open(chartArea()) {
            store.chartArea = listOf(
                it.left.toFloat() / width, it.top.toFloat() / height,
                it.right.toFloat() / width, it.bottom.toFloat() / height
            ).joinToString(",")
        }
    }

    private fun toBitmap(image: Image): Bitmap {
        val plane = image.planes[0]
        val rowWidth = plane.rowStride / plane.pixelStride
        val padded = Bitmap.createBitmap(rowWidth, image.height, Bitmap.Config.ARGB_8888)
        padded.copyPixelsFromBuffer(plane.buffer)
        return if (rowWidth == image.width) padded
        else Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
    }

    private fun requestAiBias() {
        if (!active || aiJob?.isActive == true) return
        val frame = latestFrame ?: return
        val wait = client.cooldownRemainingMs()
        if (wait > 0) {
            overlay.showMessage("Wait ${(wait + 999) / 1000}s")
            return
        }
        val mask = overlay.bounds()
        overlay.showMessage("AI...")
        aiJob = scope.launch {
            val area = liveChartArea() ?: chartArea()
            val local = withContext(Dispatchers.Default) { LocalFrameAnalyzer.analyze(frame, area, mask) }
            if (local.signal == Signal.PROTECTED) {
                overlay.update(Signal.PROTECTED, local.label)
                return@launch
            }
            when (val reply = client.requestBias(frame, mask)) {
                is GeminiBiasClient.Result.Success -> {
                    aiHoldUntil = System.currentTimeMillis() + 10_000L
                    overlay.update(reply.signal, "AI ${reply.confidence}% ${reply.reason}")
                }
                is GeminiBiasClient.Result.Failure -> {
                    aiHoldUntil = System.currentTimeMillis() + 4_000L
                    overlay.showMessage(reply.message)
                }
            }
        }
    }

    override fun onDestroy() {
        running = false
        active = false
        watchJob?.cancel()
        scope.cancel()
        overlay.hide()
        exitPopup.hide()
        marker.hide()
        selector.close()
        virtualDisplay?.release()
        virtualDisplay = null
        reader?.close()
        reader = null
        projection?.let {
            it.unregisterCallback(projectionCallback)
            it.stop()
        }
        projection = null
        screenReader.close()
        latestFrame = null
        super.onDestroy()
    }
}
