package ca.whitewolf.heyclaude

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import android.widget.Toast
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL

/**
 * Updates the app from the repository's GitHub releases ("Hey Claude 0.1.N", tag hey-claude-v0.1.N,
 * one APK each). N is the build number, which is also the app's versionCode.
 */
object Updater {
    private const val RELEASES = "https://api.github.com/repos/mastifdogo/claudeskills/releases?per_page=30"
    private const val TAG_PREFIX = "hey-claude-v"

    data class Release(val name: String, val code: Long, val apkUrl: String)

    fun installedCode(c: Context): Long {
        val info = c.packageManager.getPackageInfo(c.packageName, 0)
        return if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    }

    fun installedName(c: Context): String = c.packageManager.getPackageInfo(c.packageName, 0).versionName ?: "?"

    /** The newest release with an APK. Network: call off the main thread. */
    fun latest(): Release? {
        val conn = (URL(RELEASES).openConnection() as HttpURLConnection).apply {
            setRequestProperty("Accept", "application/vnd.github+json")
            connectTimeout = 15_000; readTimeout = 15_000
        }
        val body = try { conn.inputStream.bufferedReader().readText() } finally { conn.disconnect() }
        val arr = JSONArray(body)
        var best: Release? = null
        for (k in 0 until arr.length()) {
            val r = arr.getJSONObject(k)
            val tag = r.optString("tag_name")
            if (!tag.startsWith(TAG_PREFIX) || r.optBoolean("draft")) continue
            val code = tag.substringAfterLast('.').toLongOrNull() ?: continue
            val assets = r.optJSONArray("assets") ?: continue
            val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
                .firstOrNull { it.optString("name").endsWith(".apk") } ?: continue
            if (best == null || code > best.code)
                best = Release(r.optString("name", tag), code, apk.getString("browser_download_url"))
        }
        return best
    }

    /** Downloads the APK and hands it to Android's installer. Network: call off the main thread. */
    fun install(c: Context, r: Release, progress: (String) -> Unit) {
        val pi = c.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(c.packageName)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = pi.createSession(params)
        pi.openSession(id).use { session ->
            var conn = URL(r.apkUrl).openConnection() as HttpURLConnection
            // GitHub sends the file from another host; follow the redirects by hand to be safe.
            repeat(5) {
                conn.instanceFollowRedirects = false
                val code = conn.responseCode
                if (code in 300..399) {
                    val next = conn.getHeaderField("Location"); conn.disconnect()
                    conn = URL(URL(r.apkUrl), next).openConnection() as HttpURLConnection
                } else return@repeat
            }
            val total = conn.contentLengthLong
            conn.inputStream.use { input ->
                session.openWrite("app.apk", 0, total).use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L; var lastPct = -1
                    while (true) {
                        val n = input.read(buf); if (n < 0) break
                        out.write(buf, 0, n); done += n
                        if (total > 0) { val pct = (done * 100 / total).toInt(); if (pct != lastPct && pct % 10 == 0) { lastPct = pct; progress("Downloading… $pct%") } }
                    }
                    session.fsync(out)
                }
            }
            conn.disconnect()
            progress("Installing…")
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val status = PendingIntent.getBroadcast(c, id, Intent(c, UpdateReceiver::class.java), flags)
            session.commit(status.intentSender)
        }
    }
}

/** Hears back from Android's installer: asks the user to confirm, or reports how it went. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        when (val s = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                c.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            PackageInstaller.STATUS_SUCCESS -> Toast.makeText(c, "Hey Claude updated", Toast.LENGTH_LONG).show()
            else -> {
                val msg = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "error $s"
                Log.e(WakeService.TAG, "update failed: $msg")
                val hint = if (s == PackageInstaller.STATUS_FAILURE_CONFLICT || s == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE)
                    " Uninstall this version and install the new one by hand once; after that updates work here." else ""
                Toast.makeText(c, "Update failed: $msg.$hint", Toast.LENGTH_LONG).show()
            }
        }
    }
}
