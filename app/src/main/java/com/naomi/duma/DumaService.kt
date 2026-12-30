package com.naomi.duma

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer

/**
 * Foreground microphone service.
 *
 * WAKE mode: Vosk recognizer with a tiny grammar around "hey duma".
 * COMMAND mode (6 s after wake / tap-to-talk): Vosk recognizer with the
 * car-command grammar; transcript is matched to the dictionary and the
 * Chinese phrase is spoken. Mic input is discarded while speaking so
 * Duma does not hear itself, then WAKE mode resumes.
 *
 * Started only from the foreground UI (Android 14 microphone FGS rule).
 */
class DumaService : Service() {

    companion object {
        const val ACTION_START = "com.naomi.duma.START"
        const val ACTION_TALK = "com.naomi.duma.TALK"
        const val ACTION_STOP = "com.naomi.duma.STOP"

        private const val CHANNEL_ID = "duma_listening"
        private const val NOTIF_ID = 1001
        private const val SAMPLE_RATE = 16000
        private const val COMMAND_TIMEOUT_MS = 6000L

        // "duma" is not a standard English word, so it may be out of the
        // small model's lexicon (OOV). Phonetic approximations are included
        // so one of them has a chance to match how Vosk hears the name.
        // The log shows what was actually heard, for tuning in build 2.
        private val WAKE_VARIANTS = listOf(
            "hey duma", "hey do ma", "hey doom a", "hey duma please",
            "hey do more", "hey duma duma"
        )
        private val WAKE_GRAMMAR: String =
            (WAKE_VARIANTS + "[unk]").joinToString(
                prefix = "[\"", separator = "\", \"", postfix = "\"]"
            )

        @Volatile var instance: DumaService? = null
            private set

        val isRunning: Boolean get() = instance != null
    }

    private enum class Mode { WAKE, COMMAND, SPEAKING }

    @Volatile private var running = false
    @Volatile private var mode = Mode.WAKE
    @Volatile private var commandDeadline = 0L
    @Volatile private var lastPartial = ""

    private var worker: Thread? = null
    private var audioRecord: AudioRecord? = null
    private var model: Model? = null
    private var wakeRecognizer: Recognizer? = null
    private var commandRecognizer: Recognizer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var toneGenerator: ToneGenerator? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        Speaker.init(this)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                DumaLog.log("Listening stopped")
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TALK -> {
                startForegroundWithNotification()
                ensureWorkerStarted()
                startCommandListen("Tap-to-talk")
            }
            else -> { // ACTION_START or null restart
                startForegroundWithNotification()
                ensureWorkerStarted()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null
        try { wakeRecognizer?.close() } catch (_: Exception) {}
        try { commandRecognizer?.close() } catch (_: Exception) {}
        try { model?.close() } catch (_: Exception) {}
        wakeRecognizer = null
        commandRecognizer = null
        model = null
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
        toneGenerator?.release()
        toneGenerator = null
        if (instance === this) instance = null
        DumaLog.setStatus("Idle")
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Public controls used by MainActivity (same process)
    // ------------------------------------------------------------------

    /** Manual backup 2/5: listen for one command without the wake word. */
    fun startCommandListen(source: String) {
        if (mode == Mode.SPEAKING) {
            DumaLog.log("$source ignored — Duma is speaking")
            return
        }
        beep()
        vibrate(60)
        lastPartial = ""
        commandRecognizer?.reset()
        mode = Mode.COMMAND
        commandDeadline = System.currentTimeMillis() + COMMAND_TIMEOUT_MS
        DumaLog.setStatus("Listening for command…")
        DumaLog.log("$source — say your command")
    }

    /** Manual backup 1/3: speak a Chinese command, pausing the mic. */
    fun speakChinese(chinese: String) {
        if (mode == Mode.SPEAKING) {
            DumaLog.log("Already speaking, ignoring: $chinese")
            return
        }
        mode = Mode.SPEAKING
        DumaLog.setStatus("Speaking to car…")
        Speaker.speakCommand(this, chinese) { resumeWake() }
    }

    fun speakWakeOnly() {
        if (mode == Mode.SPEAKING) return
        mode = Mode.SPEAKING
        DumaLog.setStatus("Speaking wake phrase…")
        Speaker.speakWakeOnly(this) { resumeWake() }
    }

    private fun resumeWake() {
        wakeRecognizer?.reset()
        commandRecognizer?.reset()
        lastPartial = ""
        mode = Mode.WAKE
        DumaLog.setStatus("Listening for “Hey Duma”")
    }

    // ------------------------------------------------------------------
    // Worker thread: AudioRecord -> Vosk
    // ------------------------------------------------------------------

    private fun ensureWorkerStarted() {
        if (worker?.isAlive == true) return
        if (!ModelManager.isReady(this)) {
            DumaLog.log("ERROR: voice model not downloaded yet")
            DumaLog.setStatus("Download the voice model first")
            stopSelf()
            return
        }
        running = true
        worker = Thread({ runLoop() }, "duma-listener").apply { start() }
    }

    private fun runLoop() {
        try {
            acquireWakeLock()
            val modelPath = ModelManager.modelDir(this).absolutePath
            DumaLog.log("Loading voice model…")
            val loadedModel = Model(modelPath)
            model = loadedModel

            val wakeRec = Recognizer(loadedModel, SAMPLE_RATE.toFloat())
            wakeRec.setGrammar(WAKE_GRAMMAR)
            wakeRecognizer = wakeRec

            val cmdRec = Recognizer(loadedModel, SAMPLE_RATE.toFloat())
            cmdRec.setGrammar(grammarJson(Commands.grammarPhrases))
            commandRecognizer = cmdRec

            val minBuffer = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val bufferSize = maxOf(minBuffer, SAMPLE_RATE) // ~0.5 s of 16-bit mono
            @Suppress("MissingPermission") // RECORD_AUDIO checked in UI before start
            val record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                DumaLog.log("ERROR: microphone could not be opened")
                DumaLog.setStatus("Microphone error")
                record.release()
                stopSelf()
                return
            }
            audioRecord = record
            record.startRecording()
            DumaLog.setStatus("Listening for “Hey Duma”")
            DumaLog.log("Listening for “Hey Duma” (screen may be locked)")

            val buffer = ByteArray(4096)
            while (running) {
                val read = record.read(buffer, 0, buffer.size)
                if (read <= 0) {
                    if (read < 0) DumaLog.log("AudioRecord read error: $read")
                    continue
                }
                when (mode) {
                    Mode.SPEAKING -> {
                        // Discard mic input while speaking to the car.
                    }
                    Mode.WAKE -> {
                        val isFinal = wakeRec.acceptWaveForm(buffer, read)
                        val text = if (isFinal) resultText(wakeRec.result)
                                   else partialText(wakeRec.partialResult)
                        if (text.isNotEmpty() && isWakePhrase(text)) {
                            onWakeDetected(text)
                        }
                    }
                    Mode.COMMAND -> {
                        val isFinal = cmdRec.acceptWaveForm(buffer, read)
                        if (isFinal) {
                            val text = resultText(cmdRec.result)
                            if (text.isNotEmpty()) {
                                handleCommandTranscript(text)
                            }
                        } else {
                            val partial = partialText(cmdRec.partialResult)
                            if (partial.isNotEmpty() && partial != lastPartial) {
                                lastPartial = partial
                                DumaLog.setHeard(partial)
                            }
                            if (System.currentTimeMillis() > commandDeadline) {
                                if (lastPartial.isNotEmpty()) {
                                    handleCommandTranscript(lastPartial)
                                } else {
                                    DumaLog.log("No command heard — back to wake listening")
                                    resumeWake()
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            DumaLog.log("Listener error: ${e.javaClass.simpleName}: ${e.message}")
            DumaLog.setStatus("Listener error — see log")
        } finally {
            try { audioRecord?.stop() } catch (_: Exception) {}
        }
    }

    private fun onWakeDetected(heard: String) {
        DumaLog.log("Wake phrase heard: \"$heard\"")
        DumaLog.setHeard(heard)
        bringActivityToFront()
        startCommandListen("Hey Duma")
    }

    private fun handleCommandTranscript(text: String) {
        DumaLog.setHeard(text)
        val cmd = Commands.match(text)
        if (cmd != null) {
            DumaLog.setMatched("${cmd.label} → ${cmd.chinese}")
            DumaLog.log("Heard \"$text\" → ${cmd.label} (${cmd.chinese})")
            speakChinese(cmd.chinese)
        } else {
            DumaLog.setMatched("No match for \"$text\"")
            DumaLog.log("Heard \"$text\" — no command matched. Try a tap button.")
            errorBeep()
            resumeWake()
        }
    }

    private fun isWakePhrase(text: String): Boolean {
        val t = text.lowercase().trim()
        return WAKE_VARIANTS.any { t == it || t.startsWith("$it ") || t.endsWith(" $it") }
    }

    private fun resultText(json: String): String = try {
        JSONObject(json).optString("text", "").trim()
    } catch (_: Exception) { "" }

    private fun partialText(json: String): String = try {
        JSONObject(json).optString("partial", "").trim()
    } catch (_: Exception) { "" }

    private fun grammarJson(phrases: List<String>): String =
        phrases.joinToString(prefix = "[\"", separator = "\", \"", postfix = "\"]") {
            it.replace("\"", "")
        }

    // ------------------------------------------------------------------
    // Notification / foreground
    // ------------------------------------------------------------------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Duma listening", NotificationManager.IMPORTANCE_LOW
            ).apply { description = "Shown while Duma listens for Hey Duma" }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun startForegroundWithNotification() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // Talk: opens the activity (over the lock screen) and starts
        // command listening — manual backup 5.
        val talkIntent = Intent(this, MainActivity::class.java).apply {
            action = ACTION_TALK
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val talkPending = PendingIntent.getActivity(
            this, 1, talkIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, DumaService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this, 2, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Duma is listening")
            .setContentText("Say “Hey Duma”, or tap Talk")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_btn_speak_now, "Talk", talkPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPending)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    private fun bringActivityToFront() {
        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            startActivity(intent)
        } catch (e: Exception) {
            // Android may block background activity starts; listening and
            // speaking still work without the screen.
            DumaLog.log("Could not bring Duma screen to front: ${e.message}")
        }
    }

    // ------------------------------------------------------------------
    // Sounds / vibration / wake lock
    // ------------------------------------------------------------------

    private fun beep() {
        try {
            if (toneGenerator == null) {
                toneGenerator = ToneGenerator(AudioManager.STREAM_MUSIC, 80)
            }
            toneGenerator?.startTone(ToneGenerator.TONE_PROP_BEEP, 180)
        } catch (_: Exception) {}
    }

    private fun errorBeep() {
        try {
            if (toneGenerator == null) {
                toneGenerator = ToneGenerator(AudioManager.STREAM_MUSIC, 80)
            }
            toneGenerator?.startTone(ToneGenerator.TONE_PROP_NACK, 250)
        } catch (_: Exception) {}
    }

    private fun vibrate(ms: Long) {
        try {
            val vibrator: Vibrator? =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE)
                        as? VibratorManager
                    vm?.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                }
            vibrator?.vibrate(
                VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE)
            )
        } catch (_: Exception) {}
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "Duma::Listening"
            ).apply {
                setReferenceCounted(false)
                acquire(4 * 60 * 60 * 1000L) // max 4 h, released on destroy
            }
        } catch (_: Exception) {}
    }
}
