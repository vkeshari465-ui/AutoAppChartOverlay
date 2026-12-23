package com.example.autoappchartoverlay.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Installs newer GitHub releases. Android still asks the user to confirm. */
object Updater {
    const val ACTION_STATUS = "com.example.autoappchartoverlay.INSTALL_STATUS"
    private const val LATEST =
        "https://api.github.com/repos/vkeshari465-ui/AutoAppChartOverlay/releases/latest"

    data class Release(val build: Int, val url: String)

    fun latest(): Release {
        val connection = URL(LATEST).openConnection() as HttpURLConnection
        connection.connectTimeout = 10_000
        connection.readTimeout = 10_000
        try {
            val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            return Release(
                json.getString("tag_name").removePrefix("build-").toInt(),
                json.getJSONArray("assets").getJSONObject(0).getString("browser_download_url")
            )
        } finally {
            connection.disconnect()
        }
    }

    fun install(
        context: Context, release: Release, target: Class<*>,
        onProgress: (doneBytes: Long, totalBytes: Long) -> Unit
    ) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(context.packageName)
        // Android 12+ can skip the prompt once this app has installed its own update before.
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            val connection = URL(release.url).openConnection() as HttpURLConnection
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            try {
                session.openWrite("app.apk", 0, -1).use { out ->
                    val total = connection.contentLengthLong
                    var done = 0L
                    var shown = 0L
                    connection.inputStream.use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            out.write(buffer, 0, count)
                            done += count
                            if (done - shown >= 256 * 1024 || done == total) {
                                shown = done
                                onProgress(done, total)
                            }
                        }
                    }
                    session.fsync(out)
                }
            } finally {
                connection.disconnect()
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val status = PendingIntent.getActivity(
                context, id, Intent(context, target).setAction(ACTION_STATUS), flags
            )
            session.commit(status.intentSender)
        }
    }
}
