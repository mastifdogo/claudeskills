package ca.whitewolf.heyclaude

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.ServiceCompat
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.StorageService

/**
 * Listens for "Hey Claude" with Vosk (offline, nothing leaves the phone), then opens Claude.
 * While Claude has the microphone the service lets go of it, and starts listening again once
 * no other app has been recording for a little while (Claude's voice chat has ended).
 */
class WakeService : Service() {

    companion object {
        const val TAG = "HeyClaude"
        const val CLAUDE = "com.anthropic.claude"
        const val ACTION_STOP = "stop"
        const val ACTION_RESUME = "resume"
        const val CHANNEL = "listening"
        const val NOTIF_ID = 1
        private const val RATE = 16000

        // Vosk only hears the words in this list; anything else comes back as [unk].
        // "cloud" and "clod" are there in case the model's word list spells the name differently.
        val PHRASES = setOf("hey claude", "hey cloud", "hey clod", "hi claude", "okay claude")

        @Volatile var status: String = "Stopped"
            private set

        fun prefs(c: Context) = c.getSharedPreferences("settings", Context.MODE_PRIVATE)
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var am: AudioManager
    private var model: Model? = null
    @Volatile private var listening = false
    private var thread: Thread? = null
    private var btOn = false
    private var cpuLock: PowerManager.WakeLock? = null
    private var quietPolls = 0
    private var waitingSince = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        am = getSystemService(AUDIO_SERVICE) as AudioManager
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Listening for Hey Claude", NotificationManager.IMPORTANCE_LOW))
        val type = if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        ServiceCompat.startForeground(this, NOTIF_ID, notification("Loading the speech model…"), type)
        cpuLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HeyClaude:listen").apply { setReferenceCounted(false); acquire() }
        setStatus("Loading the speech model…")
        StorageService.unpack(this, "model-en-us", "model",
            { m -> model = m; startListening() },
            { e -> Log.e(TAG, "model", e); setStatus("Couldn't load the speech model: ${e.message}") })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
            ACTION_RESUME -> { main.removeCallbacks(pollClaude); if (model != null) startListening() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        stopListening()
        model?.close()
        cpuLock?.release()
        status = "Stopped"
        super.onDestroy()
    }

    // ---------- listening ----------

    @SuppressLint("MissingPermission")
    private fun startListening() {
        if (listening) return
        val m = model ?: return
        val wantBt = prefs(this).getBoolean("earbuds", false)
        btOn = wantBt && startBluetoothMic()
        val source = if (btOn) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.VOICE_RECOGNITION
        val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord(source, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, RATE))
        } catch (e: Exception) { setStatus("Microphone not allowed. Open the app and allow it."); return }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); setStatus("Couldn't open the microphone."); stopBluetoothMic(); return }

        listening = true
        val where = if (btOn) "earbuds" else if (wantBt) "phone mic (no earbuds found)" else "phone mic"
        setStatus("Listening for “Hey Claude” on the $where")
        val gate = prefs(this).getBoolean("voiceGate", true)
        val media = MediaCommands.enabled(this)
        thread = Thread {
            val words = PHRASES + (if (media) MediaCommands.PHRASES.keys else emptySet())
            val grammar = org.json.JSONArray(words.toList() + "[unk]").toString()
            val recognizer = Recognizer(m, RATE.toFloat(), grammar)
            val buf = ShortArray(RATE / 10)            // 100 ms of sound per read
            val preRoll = ArrayDeque<ShortArray>()      // the half second before speech starts
            var floor = 200.0                           // background noise level, learned as it goes
            var talking = !gate                         // with the gate off, the recognizer always runs
            var quietReads = 0

            // Returns true when the loop should stop (the wake word was heard).
            fun handle(json: String): Boolean {
                val text = JSONObject(json).optString("text").trim()
                if (text.isEmpty()) return false
                Log.d(TAG, "heard: $text")
                if (text in PHRASES) { main.post { onWakeWord() }; return true }
                MediaCommands.PHRASES[text]?.let { cmd -> main.post { setStatus(MediaCommands.run(this, cmd) + ". Still listening.") } }
                return false
            }

            try {
                rec.startRecording()
                while (listening) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    val chunk = if (n == buf.size) buf.copyOf() else buf.copyOf(n)
                    if (gate) {
                        var sum = 0.0
                        for (v in chunk) sum += v.toDouble() * v
                        val level = Math.sqrt(sum / chunk.size)
                        if (!talking) {
                            // Quiet: just track the background level and keep a little sound back.
                            floor = floor * 0.97 + level * 0.03
                            if (level > maxOf(floor * 2.5, 300.0)) {
                                talking = true; quietReads = 0
                                for (c in preRoll) recognizer.acceptWaveForm(c, c.size)
                                preRoll.clear()
                            } else {
                                preRoll.addLast(chunk); if (preRoll.size > 5) preRoll.removeFirst()
                                continue
                            }
                        } else {
                            quietReads = if (level < maxOf(floor * 1.8, 220.0)) quietReads + 1 else 0
                        }
                    }
                    if (recognizer.acceptWaveForm(chunk, chunk.size) && handle(recognizer.result)) break
                    if (gate && quietReads >= 8) {
                        // About a second of quiet: finish what was said, then stop the recognizer until the next sound.
                        talking = false; quietReads = 0
                        if (handle(recognizer.finalResult)) break
                        recognizer.reset()
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "listen loop", e)
            } finally {
                try { rec.stop() } catch (_: Exception) {}
                rec.release()
                recognizer.close()
            }
        }.also { it.start() }
    }

    private fun stopListening() {
        listening = false
        thread?.join(1500)
        thread = null
        stopBluetoothMic()
    }

    // ---------- the wake word was heard ----------

    private fun onWakeWord() {
        stopListening()                 // give the microphone to Claude
        setStatus("Opened Claude. Listening again once Claude's voice chat ends.")
        wakeScreen()
        openClaude(this)
        waitingSince = System.currentTimeMillis()
        quietPolls = 0
        main.postDelayed(pollClaude, 15_000)
    }

    /** Starts listening again once no other app has used the microphone for about 10 seconds. */
    private val pollClaude = object : Runnable {
        override fun run() {
            val others = am.activeRecordingConfigurations.size
            quietPolls = if (others == 0) quietPolls + 1 else 0
            if (quietPolls >= 4) startListening() else main.postDelayed(this, 3_000)
        }
    }

    @Suppress("DEPRECATION")
    private fun wakeScreen() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (pm.isInteractive) return
        pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "HeyClaude:screen")
            .acquire(10_000)
    }

    // ---------- earbud (Bluetooth) microphone ----------

    @Suppress("DEPRECATION")
    private fun startBluetoothMic(): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= 31) {
                val dev = am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO } ?: return false
                am.mode = AudioManager.MODE_IN_COMMUNICATION
                am.setCommunicationDevice(dev)
            } else {
                if (!am.isBluetoothScoAvailableOffCall) return false
                am.mode = AudioManager.MODE_IN_COMMUNICATION
                am.startBluetoothSco()
                am.isBluetoothScoOn = true
                Thread.sleep(1500)      // the earbud link takes a moment to come up
                true
            }
        } catch (e: Exception) { Log.e(TAG, "bluetooth", e); false }
    }

    @Suppress("DEPRECATION")
    private fun stopBluetoothMic() {
        if (!btOn) return
        btOn = false
        try {
            if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
            else { am.isBluetoothScoOn = false; am.stopBluetoothSco() }
            am.mode = AudioManager.MODE_NORMAL
        } catch (e: Exception) { Log.e(TAG, "bluetooth off", e) }
    }

    // ---------- notification ----------

    private fun setStatus(s: String) {
        status = s
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(s))
        sendBroadcast(Intent("ca.whitewolf.heyclaude.STATUS").setPackage(packageName))
    }

    private fun notification(text: String): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
        val stop = PendingIntent.getService(this, 1, Intent(this, WakeService::class.java).setAction(ACTION_STOP), flags)
        val resume = PendingIntent.getService(this, 2, Intent(this, WakeService::class.java).setAction(ACTION_RESUME), flags)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("Hey Claude")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Listen now", resume).build())
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }
}

/** Actions an assistant app may answer to, most likely to start a voice chat first. */
val ASSIST_ACTIONS = listOf(
    "android.intent.action.VOICE_ASSIST",
    Intent.ACTION_VOICE_COMMAND,
    "android.speech.action.VOICE_SEARCH_HANDS_FREE",
    Intent.ACTION_ASSIST,
)

/** The intents openClaude tries, in order, each with a short label for the "what Claude can open" page. */
fun claudeIntents(c: Context): List<Pair<String, Intent>> {
    val p = WakeService.prefs(c)
    val out = mutableListOf<Pair<String, Intent>>()
    // 1. A screen picked by hand on the "what Claude can open" page.
    p.getString("component", null)?.let { ComponentName.unflattenFromString(it) }?.let {
        out += "picked screen ${it.shortClassName}" to Intent(Intent.ACTION_MAIN).setComponent(it)
    }
    if (p.getBoolean("assistant", true)) {
        // 2. Claude's own assistant screens, if it has any.
        for (a in ASSIST_ACTIONS) out += "$a (Claude)" to Intent(a).setPackage(WakeService.CLAUDE)
        // 3. The same requests sent to whatever app is the default assistant; used only if that is Claude.
        for (a in ASSIST_ACTIONS) out += "$a (default assistant)" to Intent(a)
    }
    // 4. Plain launch: the home screen.
    c.packageManager.getLaunchIntentForPackage(WakeService.CLAUDE)?.let { out += "plain launch" to it }
    return out
}

/** Where an intent would go: the Claude activity it reaches, or null if it doesn't reach Claude. */
fun claudeTarget(c: Context, i: Intent): ComponentName? {
    if (i.component != null) return i.component
    val r = c.packageManager.resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo ?: return null
    return if (r.packageName == WakeService.CLAUDE) ComponentName(r.packageName, r.name) else null
}

/**
 * Opens Claude. With Shizuku set up, asks Android for the assistant the way the power button does,
 * which starts Claude's voice chat; otherwise (or if that fails) opens a picked screen, then Claude's
 * assistant screen if it has one, otherwise the app itself.
 */
fun openClaude(c: Context): Boolean {
    if (PowerButtonRoute.ready(c)) {
        val app = c.applicationContext
        PowerButtonRoute.trigger { openClaudeScreens(app) }
        return true
    }
    return openClaudeScreens(c)
}

/** Opens one of Claude's screens directly: a picked screen, its assistant screen, or the app itself. */
fun openClaudeScreens(c: Context): Boolean {
    for ((label, i) in claudeIntents(c)) {
        if (claudeTarget(c, i) == null) continue
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        try { c.startActivity(i); Log.d(WakeService.TAG, "opened with $label"); return true }
        catch (e: Exception) { Log.e(WakeService.TAG, "open $label", e) }
    }
    return false
}
