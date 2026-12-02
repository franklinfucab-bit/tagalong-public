package org.ee475.tagalong.net

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * In-app OTA from the development laptop on the same Wi-Fi.
 *
 * Laptop serves (tools/publish_ota.ps1):  <base>/version.json  {"versionCode":N,"versionName":"..","apk":"tagalong-latest.apk"}
 * The app downloads the APK straight into a PackageInstaller session (no browser, no file picker).
 * Android still shows one "Update?" confirmation per install; apps cannot skip that.
 */
object Updater {
    const val ACTION_INSTALL_STATUS = "org.ee475.tagalong.INSTALL_STATUS"

    class Release(val versionCode: Long, val versionName: String, val apkUrl: String)

    fun fetchRelease(base: String): Release {
        val root = base.trimEnd('/')
        val json = JSONObject(httpGet("$root/version.json").toString(Charsets.UTF_8))
        val apk = json.getString("apk")
        return Release(json.getLong("versionCode"), json.optString("versionName", "?"),
            if (apk.startsWith("http")) apk else "$root/$apk")
    }

    /** Streams the APK into an installer session and commits it. Call off the main thread. */
    fun downloadAndInstall(context: Context, release: Release, progress: (Int) -> Unit) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(context.packageName)
        val sessionId = installer.createSession(params)
        try {
            installer.openSession(sessionId).use { session ->
                val conn = open(release.apkUrl)
                val total = conn.contentLengthLong
                conn.inputStream.use { input ->
                    session.openWrite("tagalong.apk", 0, total).use { out ->
                        val buf = ByteArray(64 * 1024)
                        var done = 0L
                        var lastPct = -1
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            val pct = if (total > 0) (done * 100 / total).toInt() else 0
                            if (pct != lastPct) { progress(pct); lastPct = pct }
                        }
                        if (total > 0 && done != total) throw IOException("下载不完整：$done/$total")
                        session.fsync(out)
                    }
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
                val status = PendingIntent.getBroadcast(context, sessionId,
                    Intent(ACTION_INSTALL_STATUS).setPackage(context.packageName), flags)
                session.commit(status.intentSender)
            }
        } catch (e: Exception) {
            try { installer.abandonSession(sessionId) } catch (_: Exception) {}
            throw e
        }
    }

    /** Receives installer results; asks Android to show its confirmation screen when required. */
    class StatusReceiver(private val report: (String) -> Unit) : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                    if (confirm != null) context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    report("请在系统弹窗里点\"更新\"")
                }
                PackageInstaller.STATUS_SUCCESS -> report("更新完成")
                else -> report("安装失败：" + (intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "未知原因"))
            }
        }
    }

    private fun open(url: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 5000
        conn.readTimeout = 30000
        if (conn.responseCode != 200) throw IOException("HTTP ${conn.responseCode}: $url")
        return conn
    }

    private fun httpGet(url: String): ByteArray = open(url).inputStream.use { it.readBytes() }
}
