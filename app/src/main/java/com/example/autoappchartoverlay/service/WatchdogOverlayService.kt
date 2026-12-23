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
import com.example.autoappchartoverlay.overlay.ArrowOverlayController
import com.example.autoappchartoverlay.overlay.Signal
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
        private const val POLL_MS = 1500L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var overlay: ArrowOverlayController
    private lateinit var client: GeminiBiasClient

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
        val store = SecureStore(this)
        client = GeminiBiasClient({ store.apiKey }, { store.model })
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
        } catch (e: Exception) {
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
            while (isActive) {
                updateForeground()
                val interactive = getSystemService(PowerManager::class.java).isInteractive
                setActive(interactive && foreground == target)
                if (active) analyzeLatest()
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
        val mask = overlay.bounds()
        val result = withContext(Dispatchers.Default) { LocalFrameAnalyzer.analyze(frame, mask) }
        if (!active) return
        if (result.signal == Signal.PROTECTED) {
            aiHoldUntil = 0L
            overlay.update(Signal.PROTECTED, result.label)
        } else if (System.currentTimeMillis() > aiHoldUntil && aiJob?.isActive != true) {
            overlay.update(result.signal, result.label)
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
            val local = withContext(Dispatchers.Default) { LocalFrameAnalyzer.analyze(frame, mask) }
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
        active = false
        watchJob?.cancel()
        scope.cancel()
        overlay.hide()
        virtualDisplay?.release()
        virtualDisplay = null
        reader?.close()
        reader = null
        projection?.let {
            it.unregisterCallback(projectionCallback)
            it.stop()
        }
        projection = null
        latestFrame = null
        super.onDestroy()
    }
}
