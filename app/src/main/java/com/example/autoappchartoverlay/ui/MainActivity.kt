package com.example.autoappchartoverlay.ui

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.graphics.Color
import android.net.Uri
import android.text.util.Linkify
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.example.autoappchartoverlay.BuildConfig
import com.example.autoappchartoverlay.ErrorLog
import com.example.autoappchartoverlay.ai.GeminiBiasClient
import com.example.autoappchartoverlay.analysis.SignalRecord
import com.example.autoappchartoverlay.position.Position
import com.example.autoappchartoverlay.position.PositionStore
import com.example.autoappchartoverlay.update.Updater
import com.example.autoappchartoverlay.ai.SecureStore
import com.example.autoappchartoverlay.service.WatchdogOverlayService

class MainActivity : AppCompatActivity() {

    private data class AppEntry(val label: String, val pkg: String) {
        override fun toString() = "$label\n$pkg"
    }

    private lateinit var store: SecureStore
    private lateinit var keyInput: EditText
    private lateinit var modelInput: EditText
    private lateinit var appSpinner: Spinner
    private lateinit var status: TextView
    private lateinit var ticker: TextView
    private lateinit var symbolInput: EditText
    private lateinit var reportView: TextView
    private var reportJob: Job? = null
    private lateinit var updateStatus: TextView
    private lateinit var recordView: TextView
    private lateinit var lessonsView: TextView
    private var apps: List<AppEntry> = emptyList()

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode == RESULT_OK && data != null) {
                val intent = Intent(this, WatchdogOverlayService::class.java)
                    .setAction(WatchdogOverlayService.ACTION_START)
                    .putExtra(WatchdogOverlayService.EXTRA_RESULT_CODE, result.resultCode)
                    .putExtra(WatchdogOverlayService.EXTRA_RESULT_DATA, data)
                    .putExtra(WatchdogOverlayService.EXTRA_TARGET, store.targetPackage)
                ContextCompat.startForegroundService(this, intent)
                toast("Started. Ab target app kholo.")
            } else {
                toast("Screen capture permission deny ho gayi")
            }
        }

    private val notificationLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { refreshStatus() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ErrorLog.install(this)
        store = SecureStore(this)

        fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(32))
        }
        var box = root
        fun <T : View> add(view: T): T {
            box.addView(view)
            return view
        }
        fun card(title: String) {
            val card = MaterialCardView(this).apply { radius = dp(16).toFloat() }
            box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(12), dp(16), dp(12))
            }
            card.addView(box)
            root.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
            box.addView(TextView(this).apply { text = title; textSize = 18f; setTextColor(Color.WHITE) })
        }
        fun label(text: String) = add(TextView(this).apply { this.text = text })
        fun button(text: String, action: () -> Unit) =
            add(MaterialButton(this).apply { this.text = text; setOnClickListener { action() } })

        add(TextView(this).apply { text = "Chart Overlay"; textSize = 28f; setTextColor(Color.WHITE) })

        label("Visual aid only. Financial advice nahi hai. AI galat ho sakta hai. " +
            "Tap-to-refresh par screen ki image Google Gemini ko bheji jaati hai.")
        card("Gemini AI")
        keyInput = add(EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = if (store.apiKey.isEmpty()) "API key paste karo" else "Saved (badalne ke liye type karo)"
        })
        label("Model")
        modelInput = add(EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            setText(store.model)
        })
        button("Save key + model") { save(); refreshReport() }
        card("Trading app")
        appSpinner = add(Spinner(this))
        label("Timeframe chart se apne-aap padha jaata hai. Na padh paye to ye use hoga:")
        val frames = listOf(1, 3, 5, 15, 30, 60, 240)
        add(Spinner(this)).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item,
                frames.map { if (it < 60) "$it min" else "${it / 60} hour" })
            setSelection(frames.indexOf(store.timeframe).coerceAtLeast(0))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, position: Int, id: Long) {
                    store.timeframe = frames[position]
                }
                override fun onNothingSelected(p: AdapterView<*>?) = Unit
            }
        }
        card("Permissions")
        status = label("")
        button("1. Overlay permission") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        button("2. Usage access") { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
        button("3. Notification permission") {
            if (Build.VERSION.SDK_INT >= 33) notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        card("Live overlay")
        label("Chart ki jagah apne-aap pehchani jaati hai. Time line (15:00, 18:00) " +
            "screen par dikhni chahiye. Pill par tap = poori jaankari, der tak dabao = AI check.")
        button("Start") { start() }
        button("Stop") { stopService(Intent(this, WatchdogOverlayService::class.java)) }

        card("App update (build ${BuildConfig.VERSION_CODE})")
        updateStatus = label("")
        button("Update check karo") { checkUpdate(true) }
        button("Error report share karo") {
            val data = ErrorLog.read(this)
            if (data.isEmpty()) {
                toast("Koi error record nahi hai")
            } else {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, data)
                startActivity(Intent.createChooser(send, "Error report"))
            }
        }

        card("Signal record (asli hisaab)")
        recordView = label("")
        button("Record share karo") {
            val data = SignalRecord(this).export()
            if (data.isEmpty()) {
                toast("Abhi record khali hai")
            } else {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, data)
                startActivity(Intent.createChooser(send, "Signal record"))
            }
        }
        lessonsView = label(store.lessons)
        button("Record se seekho") { learnFromRecord(true) }
        button("Record saaf karo") {
            SignalRecord(this).clear()
            store.lessons = ""
            store.lessonsDay = ""
            lessonsView.text = ""
            recordView.text = SignalRecord(this).summary()
        }

        card("Meri position (live exit alert)")
        label("Trade lene ke baad bharo. Start dabaya hua hona chahiye. App order band nahi karta.")
        val positions = PositionStore(this)
        val saved = positions.load()
        fun input(hintText: String, value: String, numeric: Boolean) = add(EditText(this).apply {
            hint = hintText
            inputType = if (numeric) {
                InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            }
            setText(value)
        })
        val coin = input("Coin, jaise INIT", saved?.coin ?: store.symbol, false)
        val sides = add(Spinner(this))
        sides.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            listOf("Long (Buy)", "Short (Sell)"))
        sides.setSelection(if (saved?.long == false) 1 else 0)
        val entry = input("Entry price", saved?.entry?.toBigDecimal()?.toPlainString().orEmpty(), true)
        val money = input("Margin (Rs)", saved?.margin?.toString().orEmpty(), true)
        val times = input("Leverage", saved?.leverage?.toString().orEmpty(), true)
        button("Tracking shuru karo") {
            val name = coin.text.toString().trim().uppercase().removeSuffix("USDT")
            val e = entry.text.toString().toDoubleOrNull()
            val a = money.text.toString().toDoubleOrNull()
            val l = times.text.toString().toDoubleOrNull()
            if (name.isEmpty() || e == null || a == null || l == null || e <= 0 || a <= 0 || l < 1) {
                toast("Sab kuch sahi bharo")
            } else {
                positions.save(Position(name, sides.selectedItemPosition == 0, e, a, l))
                toast("Tracking on. Exchange par stop-loss bhi lagao.")
            }
        }
        button("Trade band ho gaya") { positions.clear() }

        card("Risk calculator")
        fun field(hintText: String) = add(EditText(this).apply {
            hint = hintText
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        })
        val amount = field("Margin amount (Rs)")
        val lever = field("Leverage, jaise 10")
        val stop = field("Stop-loss kitne % door")
        lateinit var riskView: TextView
        button("Nuksan dekho") {
            val a = amount.text.toString().toDoubleOrNull()
            val l = lever.text.toString().toDoubleOrNull()
            val p = stop.text.toString().toDoubleOrNull()
            riskView.text = if (a == null || l == null || p == null || a <= 0 || l < 1 || p <= 0) {
                "Teeno number sahi bharo"
            } else {
                val loss = minOf(a, a * l * p / 100)
                val wipe = 100 / l
                "Position: Rs %.0f\nStop-loss par nuksan: lagbhag Rs %.0f (%.0f%% margin)\n".format(a * l, loss, loss * 100 / a) +
                    "Lagbhag %.1f%% ulti chaal par poora margin khatam.".format(wipe) +
                    (if (p >= wipe) "\n⚠ Stop-loss liquidation se door hai, ye bachayega nahi." else "") +
                    "\nFees aur slippage alag se."
            }
        }
        riskView = label("")

        card("Time aur market (live)")
        val clock = label("")
        clock.textSize = 16f
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    clock.text = marketClock()
                    delay(1000)
                }
            }
        }

        card("Live prices (har 2 second)")
        ticker = label("Loading...")
        ticker.textSize = 16f

        card("Aaj ka market report")
        symbolInput = add(EditText(this).apply {
            hint = "Coin, jaise INIT"
            setSingleLine()
            setText(store.symbol)
        })
        button("Refresh report") { save(); refreshReport() }
        reportView = label(store.report.ifEmpty { "API key save karte hi report yahan aayegi." })
        reportView.setTextIsSelectable(true)
        reportView.autoLinkMask = Linkify.WEB_URLS
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    val coin = store.symbol
                    ticker.text = withContext(Dispatchers.IO) {
                        listOf("BTC", "ETH", coin).distinct().joinToString("\n") { price(it) }
                    }
                    delay(2000)
                }
            }
        }

        setContentView(ScrollView(this).apply { fitsSystemWindows = true; addView(root) })
        loadApps()
        if (intent.action == Updater.ACTION_STATUS) onNewIntent(intent) else checkUpdate(false)
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        recordView.text = SignalRecord(this).summary()
        learnFromRecord(false)
        // A new report on the first open of each day.
        if (store.reportDay != today()) refreshReport()
    }

    private fun marketClock(): String {
        val now = ZonedDateTime.now()
        val time = DateTimeFormatter.ofPattern("HH:mm:ss, dd MMM", Locale.US)
        // NSE and NYSE holidays / early closes for late Dec 2026 and New Year 2027.
        val india = session(
            now.withZoneSameInstant(ZoneId.of("Asia/Kolkata")), LocalTime.of(9, 15), LocalTime.of(15, 30),
            setOf("2026-12-25"), emptyMap()
        )
        val us = session(
            now.withZoneSameInstant(ZoneId.of("America/New_York")), LocalTime.of(9, 30), LocalTime.of(16, 0),
            setOf("2026-12-25", "2027-01-01"), mapOf("2026-12-24" to LocalTime.of(13, 0))
        )
        return "Phone: ${now.format(time)}\nIndia (NSE): $india\nUS (NYSE): $us\nCrypto: 24x7 OPEN"
    }

    private fun session(
        now: ZonedDateTime, open: LocalTime, close: LocalTime,
        holidays: Set<String>, early: Map<String, LocalTime>
    ): String {
        fun trading(day: ZonedDateTime) = day.dayOfWeek != DayOfWeek.SATURDAY &&
            day.dayOfWeek != DayOfWeek.SUNDAY && day.toLocalDate().toString() !in holidays
        val date = now.toLocalDate().toString()
        val end = early[date] ?: close
        val isOpen = trading(now) && !now.toLocalTime().isBefore(open) && now.toLocalTime().isBefore(end)
        var target = now.with(if (isOpen) end else open)
        if (!isOpen) {
            while (!target.isAfter(now) || !trading(target)) target = target.plusDays(1)
        }
        val left = Duration.between(now, target).seconds
        val clock = "%02d:%02d:%02d".format(left / 3600, left % 3600 / 60, left % 60)
        return if (isOpen) "OPEN, band hoga $clock me" else "BAND, khulega $clock me"
    }

    private fun checkUpdate(requested: Boolean) {
        // Updates itself when allowed, but never restarts a running overlay on its own.
        val install = requested ||
            (packageManager.canRequestPackageInstalls() && !WatchdogOverlayService.running)
        if (install && !packageManager.canRequestPackageInstalls()) {
            toast("Is app ko install ki anumati do, phir dobara dabao")
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            return
        }
        updateStatus.text = "Check ho raha hai..."
        lifecycleScope.launch {
            updateStatus.text = try {
                val release = withContext(Dispatchers.IO) { Updater.latest() }
                when {
                    release.build <= BuildConfig.VERSION_CODE -> "App latest hai"
                    !install -> "Naya build ${release.build} aaya hai. Button dabao."
                    else -> {
                        updateStatus.text = "Download ho raha hai..."
                        withContext(Dispatchers.IO) {
                            Updater.install(applicationContext, release, MainActivity::class.java) { done, total ->
                                val mb = 1024f * 1024f
                                val text = if (total > 0) {
                                    "Download: %d%% (%.1f / %.1f MB)".format(done * 100 / total, done / mb, total / mb)
                                } else {
                                    "Download: %.1f MB".format(done / mb)
                                }
                                runOnUiThread { updateStatus.text = text }
                            }
                        }
                        "Install confirm karo"
                    }
                }
            } catch (e: Exception) {
                "Update fail: ${e.message}"
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action != Updater.ACTION_STATUS) return
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)?.let { startActivity(it) }
            }
            PackageInstaller.STATUS_SUCCESS -> toast("Update ho gaya")
            else -> updateStatus.text =
                "Install fail: ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}"
        }
    }

    /** Once a day, or on request, after enough results have been collected. */
    private fun learnFromRecord(asked: Boolean) {
        if (!asked && store.lessonsDay == today()) return
        val data = SignalRecord(this).export()
        // The export has one header line.
        val results = data.lines().size - 1
        if (results < 30) {
            if (asked) toast("Kam se kam 30 result chahiye, abhi ${maxOf(results, 0)} hain")
            return
        }
        lifecycleScope.launch {
            val notes = GeminiBiasClient({ store.apiKey }, { store.model }).learn(data)
            if (notes != null) {
                store.lessons = notes
                store.lessonsDay = today()
                lessonsView.text = notes
            } else if (asked) {
                toast("Seekhna fail hua, API key aur network dekho")
            }
        }
    }

    private fun today() = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    private fun refreshReport() {
        if (store.apiKey.isEmpty() || reportJob?.isActive == true) return
        reportView.text = "Aaj ki news check ho rahi hai..."
        reportJob = lifecycleScope.launch {
            val text = GeminiBiasClient({ store.apiKey }, { store.model }, { store.lessons })
                .marketReport(store.symbol, WatchdogOverlayService.lastPattern)
            val stamped = "Banaya: " + SimpleDateFormat("dd MMM, HH:mm", Locale.US).format(Date()) + "\n\n" + text
            // Only a successful report counts as today's report.
            if (text.endsWith("guarantee nahi.")) {
                store.report = stamped
                store.reportDay = today()
            }
            reportView.text = stamped
        }
    }

    /** Public Binance market data; no key needed. */
    private fun price(coin: String): String = try {
        val url = URL("https://data-api.binance.vision/api/v3/ticker/24hr?symbol=${coin}USDT")
        val connection = url.openConnection() as HttpURLConnection
        connection.connectTimeout = 4000
        connection.readTimeout = 4000
        try {
            val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            val change = json.getString("priceChangePercent").toDouble()
            "%s  %s  (%+.2f%% 24h)".format(coin, json.getString("lastPrice").trimEnd('0'), change)
        } finally {
            connection.disconnect()
        }
    } catch (e: Exception) {
        "$coin  data nahi mila"
    }

    private fun loadApps() {
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        apps = packageManager.queryIntentActivities(query, 0)
            .map { AppEntry(it.loadLabel(packageManager).toString(), it.activityInfo.packageName) }
            .filter { it.pkg != packageName }
            .distinctBy { it.pkg }
            .sortedBy { it.label.lowercase() }
        appSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, apps)
        val saved = apps.indexOfFirst { it.pkg == store.targetPackage }
        if (saved >= 0) appSpinner.setSelection(saved)
    }

    private fun save() {
        val key = keyInput.text.toString().trim()
        if (key.isNotEmpty()) {
            store.apiKey = key
            keyInput.setText("")
            keyInput.hint = "Saved (badalne ke liye type karo)"
        }
        store.model = modelInput.text.toString().trim().ifEmpty { GeminiBiasClient.DEFAULT_MODEL }
        store.symbol = symbolInput.text.toString().trim().uppercase().removeSuffix("USDT").ifEmpty { "BTC" }
        toast("Saved")
    }

    private fun start() {
        val target = apps.getOrNull(appSpinner.selectedItemPosition)
        if (target == null) return toast("Target app chuno")
        if (!Settings.canDrawOverlays(this)) return toast("Pehle overlay permission do")
        if (!hasUsageAccess()) return toast("Pehle usage access do")
        save()
        store.targetPackage = target.pkg
        stopService(Intent(this, WatchdogOverlayService::class.java))

        val manager = getSystemService(MediaProjectionManager::class.java)
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        projectionLauncher.launch(intent)
    }

    private fun hasUsageAccess(): Boolean {
        val ops = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        @Suppress("DEPRECATION")
        val mode = ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName)
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun refreshStatus() {
        fun mark(ok: Boolean) = if (ok) "OK" else "Baaki"
        val notifications = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        status.text = "\nOverlay: ${mark(Settings.canDrawOverlays(this))}\n" +
            "Usage access: ${mark(hasUsageAccess())}\n" +
            "Notifications: ${mark(notifications)}\n"
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }
}
