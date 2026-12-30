package com.naomi.duma

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView

/**
 * Duma main screen. Everything works together through one pipeline:
 *   Hey Duma (voice) / Talk button / notification Talk
 *     -> listen English -> match dictionary -> speak Chinese to car
 *   Command buttons / typed command
 *     -> skip listening -> speak Chinese to car
 *   Test controls tune the wake phrase + pause.
 */
class MainActivity : Activity(), DumaLog.Listener {

    private lateinit var statusView: TextView
    private lateinit var heardView: TextView
    private lateinit var matchedView: TextView
    private lateinit var modelView: TextView
    private lateinit var downloadButton: Button
    private lateinit var downloadProgress: ProgressBar
    private lateinit var startStopButton: Button
    private lateinit var pauseLabel: TextView
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var typeField: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Show over the lock screen and turn the screen on when woken.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }

        Speaker.init(this)
        setContentView(buildUi())
        DumaLog.addListener(this)
        requestPermissionsIfNeeded()
        refreshModelUi()
        refreshStateUi()
        onLogChanged()

        if (intent?.action == DumaService.ACTION_TALK) {
            window.decorView.postDelayed({ tapToTalk() }, 400)
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent?.action == DumaService.ACTION_TALK) {
            window.decorView.postDelayed({ tapToTalk() }, 300)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshModelUi()
        refreshStateUi()
    }

    override fun onDestroy() {
        DumaLog.removeListener(this)
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // UI construction (programmatic, large touch targets, dark)
    // ------------------------------------------------------------------

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun label(text: String, sizeSp: Float, color: Int = Color.WHITE): TextView =
        TextView(this).apply {
            this.text = text
            textSize = sizeSp
            setTextColor(color)
            setPadding(0, dp(6), 0, dp(6))
        }

    private fun bigButton(text: String, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            textSize = 17f
            minHeight = dp(60)
            setOnClickListener { onClick() }
        }

    private fun buildUi(): ScrollView {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
            setBackgroundColor(Color.parseColor("#101418"))
        }

        root.addView(label("Duma — car voice translator", 24f))
        root.addView(label(
            "Say “Hey Duma”, then your command in English. " +
                "Duma speaks Chinese to the car.", 14f, Color.LTGRAY))

        statusView = label("Status: Idle", 18f, Color.parseColor("#2ECC71"))
        root.addView(statusView)
        heardView = label("Heard: —", 15f, Color.LTGRAY)
        root.addView(heardView)
        matchedView = label("Matched: —", 15f, Color.LTGRAY)
        root.addView(matchedView)

        // --- Voice model ---
        root.addView(label("1. Voice model", 18f))
        modelView = label("", 14f, Color.LTGRAY)
        root.addView(modelView)
        downloadButton = bigButton("Download voice model (~40 MB)") { downloadModel() }
        root.addView(downloadButton)
        downloadProgress = ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 100
            visibility = android.view.View.GONE
        }
        root.addView(downloadProgress)

        // --- Listening ---
        root.addView(label("2. Listening", 18f))
        startStopButton = bigButton("Start listening for “Hey Duma”") { toggleListening() }
        root.addView(startStopButton)
        root.addView(bigButton("🎤  Tap to talk (no wake word)") { tapToTalk() })
        root.addView(bigButton("Allow unrestricted battery (recommended)") {
            requestBatteryExemption()
        })

        // --- Manual command buttons ---
        root.addView(label("3. Tap a command — speaks Chinese now", 18f))
        val grid = GridLayout(this).apply {
            columnCount = 2
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        for (cmd in Commands.all) {
            val button = Button(this).apply {
                text = "${cmd.label}\n${cmd.chinese}"
                textSize = 15f
                minHeight = dp(64)
                gravity = Gravity.CENTER
                layoutParams = GridLayout.LayoutParams().apply {
                    width = 0
                    height = ViewGroup.LayoutParams.WRAP_CONTENT
                    columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                    setMargins(dp(4), dp(4), dp(4), dp(4))
                }
                setOnClickListener { speakChinese(cmd.chinese, cmd.label) }
            }
            grid.addView(button)
        }
        root.addView(grid)

        // --- Type a command ---
        root.addView(label("4. Type an English command", 18f))
        typeField = EditText(this).apply {
            hint = "e.g. open the windows"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            textSize = 17f
            minHeight = dp(56)
        }
        root.addView(typeField)
        root.addView(bigButton("Speak typed command") { speakTyped() })

        // --- Test controls ---
        root.addView(label("5. Test / tuning", 18f))
        root.addView(bigButton("Test: speak ${Commands.CAR_WAKE} only") {
            val service = DumaService.instance
            if (service != null) service.speakWakeOnly()
            else Speaker.speakWakeOnly(this)
        })
        val outputButton = bigButton("") {}
        fun refreshOutputButton() {
            outputButton.text = if (Speaker.usePhoneSpeaker(this))
                "Duma output: PHONE speaker"
            else
                "Duma output: CAR speaker (Bluetooth)"
        }
        outputButton.setOnClickListener {
            Speaker.setUsePhoneSpeaker(this, !Speaker.usePhoneSpeaker(this))
            refreshOutputButton()
        }
        refreshOutputButton()
        root.addView(outputButton)
        val routeButton = bigButton("") {}
        fun refreshRouteButton() {
            routeButton.text = "Route: " + Speaker.ROUTE_LABELS[Speaker.routeMode(this)]
        }
        routeButton.setOnClickListener {
            Speaker.setRouteMode(this, Speaker.routeMode(this) + 1)
            refreshRouteButton()
        }
        refreshRouteButton()
        root.addView(routeButton)
        pauseLabel = label("", 15f, Color.LTGRAY)
        root.addView(pauseLabel)
        val pauseSeek = SeekBar(this).apply {
            max = 2000
            progress = Speaker.pauseMs(this@MainActivity)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, value: Int, fromUser: Boolean) {
                    val snapped = (value / 100) * 100
                    Speaker.setPauseMs(this@MainActivity, snapped)
                    updatePauseLabel(snapped)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    DumaLog.log("Pause set to ${Speaker.pauseMs(this@MainActivity)}ms")
                }
            })
        }
        root.addView(pauseSeek)
        updatePauseLabel(Speaker.pauseMs(this))

        // --- Log ---
        root.addView(label("Log", 18f))
        logView = label("", 13f, Color.parseColor("#B0BEC5")).apply {
            typeface = android.graphics.Typeface.MONOSPACE
        }
        logScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(260)
            )
            addView(logView)
        }
        root.addView(logScroll)

        return ScrollView(this).apply { addView(root) }
    }

    private fun updatePauseLabel(ms: Int) {
        pauseLabel.text = "Pause after ${Commands.CAR_WAKE}: ${ms}ms"
    }

    // ------------------------------------------------------------------
    // Actions
    // ------------------------------------------------------------------

    private fun downloadModel() {
        downloadButton.isEnabled = false
        downloadProgress.visibility = android.view.View.VISIBLE
        downloadProgress.progress = 0
        ModelManager.download(this,
            onProgress = { pct ->
                if (pct < 0) {
                    modelView.text = "Unpacking model…"
                } else {
                    downloadProgress.progress = pct
                    modelView.text = "Downloading model… $pct%"
                }
            },
            onDone = { success ->
                downloadProgress.visibility = android.view.View.GONE
                downloadButton.isEnabled = true
                refreshModelUi()
                if (!success) {
                    DumaLog.setStatus("Model download failed — check internet")
                }
            }
        )
    }

    private fun toggleListening() {
        if (DumaService.isRunning) {
            val intent = Intent(this, DumaService::class.java).apply {
                action = DumaService.ACTION_STOP
            }
            startService(intent)
            DumaLog.setStatus("Idle")
        } else {
            if (!hasMicPermission()) {
                requestPermissionsIfNeeded()
                DumaLog.log("Microphone permission needed before listening")
                return
            }
            if (!ModelManager.isReady(this)) {
                DumaLog.log("Download the voice model first")
                DumaLog.setStatus("Download the voice model first")
                return
            }
            val intent = Intent(this, DumaService::class.java).apply {
                action = DumaService.ACTION_START
            }
            // Started from foreground UI — required for mic FGS on Android 14+.
            startForegroundService(intent)
        }
        window.decorView.postDelayed({ refreshStateUi() }, 500)
    }

    private fun tapToTalk() {
        if (!hasMicPermission()) {
            requestPermissionsIfNeeded()
            DumaLog.log("Microphone permission needed for tap-to-talk")
            return
        }
        if (!ModelManager.isReady(this)) {
            DumaLog.log("Download the voice model first")
            DumaLog.setStatus("Download the voice model first")
            return
        }
        val service = DumaService.instance
        if (service != null) {
            service.startCommandListen("Tap-to-talk")
        } else {
            val intent = Intent(this, DumaService::class.java).apply {
                action = DumaService.ACTION_TALK
            }
            startForegroundService(intent)
        }
        window.decorView.postDelayed({ refreshStateUi() }, 500)
    }

    private fun speakChinese(chinese: String, labelText: String) {
        DumaLog.setMatched("$labelText → $chinese")
        val service = DumaService.instance
        if (service != null) {
            service.speakChinese(chinese)
        } else {
            Speaker.speakCommand(this, chinese)
        }
    }

    private fun speakTyped() {
        val text = typeField.text.toString().trim()
        if (text.isEmpty()) {
            DumaLog.log("Type a command first")
            return
        }
        val cmd = Commands.match(text)
        if (cmd != null) {
            DumaLog.setHeard(text)
            speakChinese(cmd.chinese, cmd.label)
        } else {
            DumaLog.setMatched("No match for \"$text\"")
            DumaLog.log("Typed \"$text\" — no command matched")
        }
    }

    private fun requestBatteryExemption() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            DumaLog.log("Battery already unrestricted for Duma")
            return
        }
        try {
            val intent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        } catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                DumaLog.log("Could not open battery settings: ${e.message}")
            }
        }
    }

    // ------------------------------------------------------------------
    // Permissions / refresh
    // ------------------------------------------------------------------

    private fun hasMicPermission(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestPermissionsIfNeeded() {
        val needed = mutableListOf<String>()
        if (!hasMicPermission()) needed.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), 100)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 100) {
            DumaLog.log(
                if (hasMicPermission()) "Microphone permission granted"
                else "Microphone permission DENIED — listening cannot work"
            )
        }
    }

    private fun refreshModelUi() {
        if (!::modelView.isInitialized) return
        if (ModelManager.isReady(this)) {
            modelView.text = "Voice model: ready ✓"
            downloadButton.text = "Voice model downloaded ✓"
            downloadButton.isEnabled = false
        } else {
            modelView.text = "Voice model: not downloaded yet"
            downloadButton.text = "Download voice model (~40 MB)"
            downloadButton.isEnabled = true
        }
    }

    private fun refreshStateUi() {
        if (!::statusView.isInitialized) return
        statusView.text = "Status: ${DumaLog.status}"
        heardView.text = "Heard: ${DumaLog.heard.ifEmpty { "—" }}"
        matchedView.text = "Matched: ${DumaLog.matched.ifEmpty { "—" }}"
        startStopButton.text =
            if (DumaService.isRunning) "Stop listening"
            else "Start listening for “Hey Duma”"
    }

    // DumaLog.Listener (main thread)
    override fun onLogChanged() {
        if (!::logView.isInitialized) return
        logView.text = DumaLog.snapshot()
        logScroll.post { logScroll.fullScroll(android.view.View.FOCUS_DOWN) }
    }

    override fun onStateChanged() {
        refreshStateUi()
    }
}
