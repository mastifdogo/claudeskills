package ca.whitewolf.heyclaude

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.KeyEvent

/**
 * "Hey Claude, play my book / play podcast / pause …": starts or stops Audible and Spotify
 * without opening Claude. Vosk only hears the exact phrases below, so each is listed in full.
 */
object MediaCommands {

    const val AUDIBLE = "com.audible.application"
    const val SPOTIFY = "com.spotify.music"

    enum class Cmd { BOOK, SPOTIFY, PAUSE, RESUME }

    private val WAKE = listOf("hey claude", "hey cloud", "hey clod", "hi claude", "okay claude")
    private val TAILS = mapOf(
        "play my book" to Cmd.BOOK, "play the book" to Cmd.BOOK, "play my audio book" to Cmd.BOOK,
        "play audible" to Cmd.BOOK, "read my book" to Cmd.BOOK,
        "play podcast" to Cmd.SPOTIFY, "play my podcast" to Cmd.SPOTIFY, "play podcasts" to Cmd.SPOTIFY,
        "play music" to Cmd.SPOTIFY, "play spotify" to Cmd.SPOTIFY,
        "pause" to Cmd.PAUSE, "stop playing" to Cmd.PAUSE, "pause it" to Cmd.PAUSE,
        "resume" to Cmd.RESUME, "keep playing" to Cmd.RESUME, "play" to Cmd.RESUME,
    )

    /** Every full phrase, e.g. "hey claude play my book", with what it does. */
    val PHRASES: Map<String, Cmd> = WAKE.flatMap { w -> TAILS.map { (t, c) -> "$w $t" to c } }.toMap()

    fun enabled(c: Context) = WakeService.prefs(c).getBoolean("media", true)

    fun run(c: Context, cmd: Cmd): String {
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return when (cmd) {
            Cmd.PAUSE -> { key(am, KeyEvent.KEYCODE_MEDIA_PAUSE); "Paused" }
            Cmd.RESUME -> { key(am, KeyEvent.KEYCODE_MEDIA_PLAY); "Playing" }
            Cmd.BOOK -> start(c, AUDIBLE, "Audible")
            Cmd.SPOTIFY -> start(c, SPOTIFY, "Spotify")
        }
    }

    /**
     * Asks the app to play: first Android's "play from search" with an empty search, which means
     * "play what you were playing", then a play button press sent to that app in case it ignored that.
     */
    private fun start(c: Context, pkg: String, name: String): String {
        try { c.packageManager.getPackageInfo(pkg, 0) } catch (e: Exception) { return "$name isn't installed" }
        try {
            c.startActivity(Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
                .setPackage(pkg)
                .putExtra(SearchManager.QUERY, "")
                .putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) { Log.d(WakeService.TAG, "$name play-from-search: ${e.message}") }
        Handler(Looper.getMainLooper()).postDelayed({ button(c, pkg) }, 2500)
        return "Playing $name"
    }

    private fun button(c: Context, pkg: String) {
        val t = SystemClock.uptimeMillis()
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            c.sendBroadcast(Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(pkg)
                .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(t, t, action, KeyEvent.KEYCODE_MEDIA_PLAY, 0)))
        }
    }

    private fun key(am: AudioManager, code: Int) {
        val t = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
        am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0))
    }
}
