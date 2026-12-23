package com.example.autoappchartoverlay.ui

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.example.autoappchartoverlay.ai.GeminiBiasClient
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
        store = SecureStore(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = (16 * resources.displayMetrics.density).toInt()
            setPadding(p, p, p, p)
        }
        fun <T : View> add(view: T): T {
            root.addView(view)
            return view
        }
        fun label(text: String) = add(TextView(this).apply { this.text = text })
        fun button(text: String, action: () -> Unit) =
            add(Button(this).apply { this.text = text; setOnClickListener { action() } })

        label("Visual aid only. Financial advice nahi hai. AI galat ho sakta hai. " +
            "Tap-to-refresh par screen ki image Google Gemini ko bheji jaati hai.")
        label("\nGemini API key")
        keyInput = add(EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = if (store.apiKey.isEmpty()) "API key paste karo" else "Saved (badalne ke liye type karo)"
        })
        label("Model")
        modelInput = add(EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            setText(store.model)
        })
        button("Save key + model") { save() }
        label("\nTarget app")
        appSpinner = add(Spinner(this))
        status = label("")
        button("1. Overlay permission") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        button("2. Usage access") { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
        button("3. Notification permission") {
            if (Build.VERSION.SDK_INT >= 33) notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        button("Start") { start() }
        button("Stop") { stopService(Intent(this, WatchdogOverlayService::class.java)) }

        setContentView(ScrollView(this).apply { fitsSystemWindows = true; addView(root) })
        loadApps()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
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
