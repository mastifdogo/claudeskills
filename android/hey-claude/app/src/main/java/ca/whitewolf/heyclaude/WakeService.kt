package ca.whitewolf.heyclaude

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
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
        private val GRAMMAR = """["hey claude", "hey cloud", "hey clod", "hi claude", "okay claude", "[unk]"]"""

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
        thread = Thread {
            val recognizer = Recognizer(m, RATE.toFloat(), GRAMMAR)
            val buf = ShortArray(RATE / 10)
            try {
                rec.startRecording()
                while (listening) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    if (recognizer.acceptWaveForm(buf, n)) {
                        val text = JSONObject(recognizer.result).optString("text").trim()
                        if (text.isNotEmpty()) Log.d(TAG, "heard: $text")
                        if (text in PHRASES) { main.post { onWakeWord() }; break }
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

/** Opens Claude: its voice assistant if it answers to one, otherwise the app itself. */
fun openClaude(c: Context): Boolean {
    val pm = c.packageManager
    val assistantFirst = WakeService.prefs(c).getBoolean("assistant", true)
    val tries = mutableListOf<Intent?>()
    if (assistantFirst) {
        tries += Intent(Intent.ACTION_VOICE_COMMAND).setPackage(WakeService.CLAUDE)
        tries += Intent(Intent.ACTION_ASSIST).setPackage(WakeService.CLAUDE)
    }
    tries += pm.getLaunchIntentForPackage(WakeService.CLAUDE)
    for (i in tries) {
        if (i == null || i.resolveActivity(pm) == null) continue
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        try { c.startActivity(i); return true } catch (e: Exception) { Log.e(WakeService.TAG, "open $i", e) }
    }
    return false
}
