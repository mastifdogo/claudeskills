package ca.whitewolf.heyclaude

import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import rikka.shizuku.Shizuku
import java.util.concurrent.TimeUnit

/**
 * Brings up the default assistant the same way a long press on the power button does.
 *
 * An ordinary app can only open Claude's screens, which skips Android's assistant system, and that
 * system is what starts Claude's voice chat. Asking it to show the assistant needs the "shell"
 * permissions that adb has, so this goes through Shizuku (a free app that lends adb's permissions
 * to apps the user allows). It runs `cmd voiceinteraction show`, the same request the power button
 * makes, and if that fails, presses the assistant key.
 */
object PowerButtonRoute {

    const val REQUEST_CODE = 42
    private val COMMANDS = listOf(
        arrayOf("cmd", "voiceinteraction", "show"),
        arrayOf("input", "keyevent", "KEYCODE_ASSIST"),
    )

    fun enabled(c: Context) = WakeService.prefs(c).getBoolean("powerButton", true)

    /** Shizuku is installed and running. */
    fun running(): Boolean = try { Shizuku.pingBinder() } catch (e: Throwable) { false }

    /** Hey Claude has been allowed in Shizuku. */
    fun allowed(): Boolean = try {
        running() && !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (e: Throwable) { false }

    fun ready(c: Context) = enabled(c) && allowed()

    /** Plain-language state for the main screen. */
    fun describe(c: Context): String = when {
        !installed(c) -> "Shizuku isn't installed."
        !running() -> "Shizuku is installed but not running. Open Shizuku and start it."
        !allowed() -> "Shizuku is running. Tap the button below to let Hey Claude use it."
        else -> "Ready: the wake word starts Claude like the power button does."
    }

    private fun installed(c: Context) = try { c.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0); true } catch (e: Exception) { false }

    /**
     * Asks Android for the assistant. Runs off the main thread; calls [fallback] on the main
     * thread if neither command worked, so the caller can open Claude the ordinary way.
     */
    fun trigger(fallback: () -> Unit) {
        val main = Handler(Looper.getMainLooper())
        Thread {
            var ok = false
            for (cmd in COMMANDS) {
                ok = run(cmd)
                Log.d(WakeService.TAG, "power-button route ${cmd.joinToString(" ")}: ${if (ok) "ok" else "failed"}")
                if (ok) break
            }
            if (!ok) main.post(fallback)
        }.start()
    }

    private fun run(cmd: Array<String>): Boolean = try {
        // newProcess is private in Shizuku's API 13 but still the simplest way to run one command.
        val m = Shizuku::class.java.getDeclaredMethod("newProcess",
            Array<String>::class.java, Array<String>::class.java, String::class.java)
        m.isAccessible = true
        val p = m.invoke(null, cmd, null, null) as Process
        val done = p.waitFor(4, TimeUnit.SECONDS)
        val err = p.errorStream.bufferedReader().readText().trim()
        val out = p.inputStream.bufferedReader().readText().trim()
        if (err.isNotEmpty() || out.isNotEmpty()) Log.d(WakeService.TAG, "${cmd[0]}: $out $err")
        if (!done) p.destroy()
        // `cmd` exits 0 even for an unknown command, so an error message also counts as failing.
        done && p.exitValue() == 0 && !err.contains("Unknown", true) && !err.contains("Exception", true) &&
            !out.contains("Unknown command", true)
    } catch (e: Throwable) { Log.e(WakeService.TAG, "power-button route", e); false }
}
