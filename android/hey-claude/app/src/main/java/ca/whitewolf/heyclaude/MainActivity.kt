package ca.whitewolf.heyclaude

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/** One screen: the permissions it needs, two settings, start and stop. */
class MainActivity : Activity() {

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var statusView: TextView
    private lateinit var micBtn: Button
    private lateinit var overlayBtn: Button
    private lateinit var batteryBtn: Button
    private lateinit var updateView: TextView
    private lateinit var shizukuView: TextView
    private lateinit var shizukuBtn: Button
    private val shizukuResult = rikka.shizuku.Shizuku.OnRequestPermissionResultListener { _, _ -> ui.post { refresh() } }
    private lateinit var updateBtn: Button
    private var newer: Updater.Release? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val p = WakeService.prefs(this)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }

        fun text(s: String, size: Float = 16f) = TextView(this).apply { text = s; textSize = size; setPadding(0, pad / 2, 0, pad / 2) }
        fun button(s: String, on: () -> Unit) = Button(this).apply { text = s; setOnClickListener { on() } }

        col.addView(text("Hey Claude", 26f))
        statusView = text("", 15f)
        col.addView(statusView)

        col.addView(text("Set up once", 18f))
        micBtn = button("Allow the microphone") { askRuntimePermissions() }
        overlayBtn = button("Allow opening over other apps") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        batteryBtn = button("Let it run in the background") {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }
        col.addView(micBtn); col.addView(overlayBtn); col.addView(batteryBtn)
        col.addView(text("Opening over other apps is what lets it bring Claude up while you're in another app or the phone is in your pocket. " +
            "For a locked phone, set your earbuds as a trusted device under Smart Lock, so the phone stays unlocked while they're connected.", 13f))

        col.addView(text("Settings", 18f))
        col.addView(Switch(this).apply {
            text = "Listen through the earbuds' microphone"
            isChecked = p.getBoolean("earbuds", false)
            setOnCheckedChangeListener { _, v -> p.edit().putBoolean("earbuds", v).apply(); if (v) askRuntimePermissions(); restartIfRunning() }
        })
        col.addView(text("Uses the earbuds as a headset the whole time it listens, so music sounds like a phone call and the battery goes faster. " +
            "Off, it listens on the phone's own microphone.", 13f))
        col.addView(Switch(this).apply {
            text = "Open Claude's voice assistant if it has one"
            isChecked = p.getBoolean("assistant", true)
            setOnCheckedChangeListener { _, v -> p.edit().putBoolean("assistant", v).apply() }
        })

        col.addView(Switch(this).apply {
            text = "Save battery: only run speech recognition when someone is talking"
            isChecked = p.getBoolean("voiceGate", true)
            setOnCheckedChangeListener { _, v -> p.edit().putBoolean("voiceGate", v).apply(); restartIfRunning() }
        })
        col.addView(text("The microphone stays on, but the part that works out the words sleeps until it hears sound louder than the background. " +
            "Turn it off if it starts missing \u201cHey Claude\u201d.", 13f))
        col.addView(Switch(this).apply {
            text = "Audiobook and podcast commands"
            isChecked = MediaCommands.enabled(this@MainActivity)
            setOnCheckedChangeListener { _, v -> p.edit().putBoolean("media", v).apply(); restartIfRunning() }
        })
        col.addView(text("Say \u201cHey Claude, play my book\u201d for Audible, \u201cHey Claude, play podcast\u201d or \u201cplay music\u201d for Spotify, " +
            "\u201cHey Claude, pause\u201d, and \u201cHey Claude, resume\u201d. These don't open Claude, and it keeps listening afterwards.", 13f))

        col.addView(text("Start voice like the power button", 18f))
        col.addView(text("Android only starts Claude's voice chat when it's asked through its assistant system, the way a long press on the power button does. " +
            "Ordinary apps aren't allowed to ask, so this uses Shizuku, a free app that lends Hey Claude the same permission a computer has over USB debugging. " +
            "Install Shizuku from the Play Store, start it with Wireless debugging (it walks you through it; after a restart you start it again), then tap the button below.", 13f))
        shizukuView = text("", 15f)
        col.addView(shizukuView)
        shizukuBtn = button("Let Hey Claude use Shizuku") { askShizuku() }
        col.addView(shizukuBtn)
        col.addView(Switch(this).apply {
            text = "Use the power-button way when Shizuku is ready"
            isChecked = PowerButtonRoute.enabled(this@MainActivity)
            setOnCheckedChangeListener { _, v -> p.edit().putBoolean("powerButton", v).apply() }
        })

        col.addView(text("Run", 18f))
        col.addView(button("Start listening") { start() })
        col.addView(button("Stop") { startService(Intent(this, WakeService::class.java).setAction(WakeService.ACTION_STOP)) })
        col.addView(button("Test: open Claude now") {
            if (!openClaude(this)) Toast.makeText(this, "Couldn't find the Claude app", Toast.LENGTH_LONG).show()
        })

        col.addView(text("Updates", 18f))
        updateView = text("Version ${Updater.installedName(this)}", 15f)
        col.addView(updateView)
        updateBtn = button("Check for updates") { onUpdateButton() }
        col.addView(updateBtn)

        col.addView(text("What Claude can open", 18f))
        col.addView(text("Lists how each way of opening Claude would land, and every screen the Claude app lets other apps open. " +
            "Tap a screen to try it now; long-press it to use it when the wake word is heard.", 13f))
        val report = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(button("Check what Claude can open") { showReport(report) })
        col.addView(report)

        setContentView(ScrollView(this).apply { addView(col) })
    }

    /** Fills [box] with where each of openClaude's tries lands and Claude's exported screens. */
    private fun showReport(box: LinearLayout) {
        box.removeAllViews()
        val pad = (8 * resources.displayMetrics.density).toInt()
        val lines = StringBuilder()
        fun line(s: String, size: Float = 13f): TextView {
            lines.append(s).append('\n')
            return TextView(this).apply { text = s; textSize = size; setPadding(0, pad / 2, 0, pad / 2) }.also { box.addView(it) }
        }

        val defaultAssistant = try { Settings.Secure.getString(contentResolver, "assistant") } catch (e: Exception) { null }
        line("Default assistant: ${defaultAssistant ?: "can't tell"}")
        line("Picked screen: ${WakeService.prefs(this).getString("component", null) ?: "none"}")

        line("Ways of opening, in the order they're tried:", 15f)
        var first = true
        for ((label, i) in claudeIntents(this)) {
            val to = claudeTarget(this, i)
            val other = if (to == null && i.component == null && i.`package` == null)
                packageManager.resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.let { " (goes to ${it.packageName})" } ?: "" else ""
            val mark = if (to != null && first) { first = false; "▶ used: " } else if (to != null) "  works: " else "  ✗ "
            line("$mark$label → ${to?.shortClassName ?: "nothing$other"}")
        }

        line("Screens the Claude app lets other apps open:", 15f)
        val acts = try {
            packageManager.getPackageInfo(WakeService.CLAUDE, PackageManager.GET_ACTIVITIES).activities.orEmpty().filter { it.exported }
        } catch (e: Exception) { line("Claude app not found."); emptyList() }
        if (acts.isEmpty()) line("none")
        for (a in acts) {
            val cn = ComponentName(a.packageName, a.name)
            line("• ${a.name}").apply {
                setOnClickListener {
                    try { startActivity(Intent(Intent.ACTION_MAIN).setComponent(cn).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    catch (e: Exception) { Toast.makeText(this@MainActivity, "Won't open: ${e.message}", Toast.LENGTH_LONG).show() }
                }
                setOnLongClickListener {
                    WakeService.prefs(this@MainActivity).edit().putString("component", cn.flattenToString()).apply()
                    Toast.makeText(this@MainActivity, "The wake word will open ${a.name}", Toast.LENGTH_LONG).show()
                    showReport(box); true
                }
            }
        }

        box.addView(Button(this).apply {
            text = "Forget the picked screen"
            setOnClickListener { WakeService.prefs(this@MainActivity).edit().remove("component").apply(); showReport(box) }
        })
        box.addView(Button(this).apply {
            text = "Copy this list"
            setOnClickListener {
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Hey Claude report", lines.toString()))
                Toast.makeText(this@MainActivity, "Copied", Toast.LENGTH_SHORT).show()
            }
        })
    }

    override fun onResume() { super.onResume(); refresh(); checkForUpdate(quiet = true) }

    private fun checkForUpdate(quiet: Boolean) {
        if (!quiet) updateView.text = "Checking…"
        Thread {
            val r = try { Updater.latest() } catch (e: Exception) { null }
            ui.post {
                val mine = Updater.installedCode(this)
                when {
                    r == null -> if (!quiet) updateView.text = "Version ${Updater.installedName(this)}. Couldn't reach GitHub."
                    r.code > mine -> { newer = r; updateView.text = "${r.name} is out (you have ${Updater.installedName(this)})."; updateBtn.text = "Install ${r.name}" }
                    else -> { newer = null; updateView.text = "Version ${Updater.installedName(this)}, the newest."; updateBtn.text = "Check for updates" }
                }
            }
        }.start()
    }

    private fun onUpdateButton() {
        val r = newer ?: return checkForUpdate(quiet = false)
        if (!packageManager.canRequestPackageInstalls()) {
            Toast.makeText(this, "Allow Hey Claude to install apps, then tap Install again", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            return
        }
        updateBtn.isEnabled = false
        Thread {
            try { Updater.install(this, r) { s -> ui.post { updateView.text = s } } }
            catch (e: Exception) { ui.post { updateView.text = "Update failed: ${e.message}" } }
            ui.post { updateBtn.isEnabled = true }
        }.start()
    }
    override fun onPause() { super.onPause(); ui.removeCallbacksAndMessages(null) }

    override fun onStart() { super.onStart(); try { rikka.shizuku.Shizuku.addRequestPermissionResultListener(shizukuResult) } catch (_: Throwable) {} }
    override fun onStop() { super.onStop(); try { rikka.shizuku.Shizuku.removeRequestPermissionResultListener(shizukuResult) } catch (_: Throwable) {} }

    private fun askShizuku() {
        when {
            PowerButtonRoute.allowed() -> Toast.makeText(this, "Already allowed", Toast.LENGTH_SHORT).show()
            PowerButtonRoute.running() -> try { rikka.shizuku.Shizuku.requestPermission(PowerButtonRoute.REQUEST_CODE) }
                catch (e: Throwable) { Toast.makeText(this, "Shizuku said no: ${e.message}", Toast.LENGTH_LONG).show() }
            else -> {
                val open = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                if (open != null) startActivity(open)
                else startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=moe.shizuku.privileged.api")))
            }
        }
    }

    private fun refresh() {
        statusView.text = WakeService.status
        mark(micBtn, granted(Manifest.permission.RECORD_AUDIO))
        mark(overlayBtn, Settings.canDrawOverlays(this))
        mark(batteryBtn, (getSystemService(POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName))
        shizukuView.text = PowerButtonRoute.describe(this)
        shizukuBtn.text = when {
            PowerButtonRoute.allowed() -> "✓ Hey Claude can use Shizuku"
            PowerButtonRoute.running() -> "Let Hey Claude use Shizuku"
            else -> "Get or open Shizuku"
        }
        shizukuBtn.isEnabled = !PowerButtonRoute.allowed()
        ui.postDelayed({ refresh() }, 1000)
    }

    private fun mark(b: Button, done: Boolean) {
        b.isEnabled = !done
        b.text = b.text.toString().removePrefix("✓ ").let { if (done) "✓ $it" else it }
    }

    private fun granted(perm: String) = checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED

    private fun askRuntimePermissions() {
        val want = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) want += Manifest.permission.POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT >= 31) want += Manifest.permission.BLUETOOTH_CONNECT
        val missing = want.filter { !granted(it) }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
    }

    private fun start() {
        if (!granted(Manifest.permission.RECORD_AUDIO)) { askRuntimePermissions(); return }
        startForegroundService(Intent(this, WakeService::class.java))
    }

    private fun restartIfRunning() {
        if (WakeService.status == "Stopped") return
        startService(Intent(this, WakeService::class.java).setAction(WakeService.ACTION_STOP))
        ui.postDelayed({ start() }, 800)
    }

}
