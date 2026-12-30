package com.naomi.duma

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.util.Locale

/**
 * Chinese speech with separated audio routing (v0.1.1).
 *
 * Naomi's car test: the car recognizes Duma from the PHONE speaker,
 * not from the car speaker (Bluetooth) — the car ignores its own
 * speaker output. So Duma renders its Chinese TTS to a file and
 * plays only its own audio on the built-in phone speaker via
 * MediaPlayer.setPreferredDevice, while music/other apps stay on
 * Bluetooth to the car. Music ducks briefly while Duma speaks.
 *
 * Output toggle: phone speaker (default, proven) or car speaker
 * (default media route, for re-testing).
 *
 * Sequence: speak 你好北鼻 -> pause -> speak Chinese command.
 */
object Speaker {

    const val PREFS = "duma"
    const val KEY_PAUSE_MS = "pause_ms"
    const val KEY_PHONE_SPEAKER = "output_phone_speaker"
    const val KEY_ROUTE_MODE = "route_mode" // 0=Auto, 1=Simultaneous, 2=Pause-all
    const val KEY_AUTO_PAUSE_ALL = "auto_pause_all" // learned: phone ignores separation
    const val DEFAULT_PAUSE_MS = 900

    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ready = false
    private var chineseOk = false
    private var appContext: Context? = null
    private var player: MediaPlayer? = null
    private var focusRequest: AudioFocusRequest? = null
    private var savedCallVolume: Int? = null
    private var routingHeld = false
    private var activePauseAll = false
    private var activeStream = AudioManager.STREAM_ALARM

    @Volatile var busy = false
        private set

    private var onDoneCallback: (() -> Unit)? = null
    private val synthCallbacks = mutableMapOf<String, (Boolean) -> Unit>()

    fun pauseMs(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_PAUSE_MS, DEFAULT_PAUSE_MS)

    fun setPauseMs(context: Context, ms: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(KEY_PAUSE_MS, ms.coerceIn(0, 2000)).apply()
    }

    fun usePhoneSpeaker(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_PHONE_SPEAKER, true)

    fun setUsePhoneSpeaker(context: Context, phone: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_PHONE_SPEAKER, phone).apply()
        DumaLog.log("Duma output: " + if (phone) "phone speaker" else "car speaker (Bluetooth)")
    }

    val ROUTE_LABELS = listOf(
        "Auto — simultaneous if phone allows, else pause-all",
        "Simultaneous — music keeps playing on car",
        "Pause-all — pause everything, Duma alone on phone")

    fun routeMode(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_ROUTE_MODE, 0)
    fun setRouteMode(context: Context, v: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_ROUTE_MODE, v % 3).apply()
        DumaLog.log("Route mode: " + ROUTE_LABELS[v % 3])
    }
    private fun autoPauseAll(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_AUTO_PAUSE_ALL, false)
    private fun learnPauseAll(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_AUTO_PAUSE_ALL, true).apply()
    }
    /** Pause-all = universal fallback for phones that ignore per-app routing. */
    private fun effectivePauseAll(context: Context): Boolean =
        usePhoneSpeaker(context) && (routeMode(context) == 2 ||
            (routeMode(context) == 0 && autoPauseAll(context)))

    /** Safe to call repeatedly; initializes TTS once. */
    fun init(context: Context) {
        if (tts != null) return
        appContext = context.applicationContext
        tts = TextToSpeech(appContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                setupLanguage()
            } else {
                DumaLog.log("TTS init failed (status=$status)")
                ready = false
            }
        }
    }

    private fun setupLanguage() {
        val engine = tts ?: return
        var result = engine.setLanguage(Locale.SIMPLIFIED_CHINESE)
        if (result == TextToSpeech.LANG_MISSING_DATA ||
            result == TextToSpeech.LANG_NOT_SUPPORTED
        ) {
            result = engine.setLanguage(Locale.CHINESE)
        }
        chineseOk = result != TextToSpeech.LANG_MISSING_DATA &&
            result != TextToSpeech.LANG_NOT_SUPPORTED
        ready = true
        if (chineseOk) {
            DumaLog.log("Chinese TTS ready")
        } else {
            DumaLog.log("ERROR: no Chinese TTS voice installed. " +
                "Install one in Settings > Text-to-speech > Google TTS > Chinese.")
            DumaLog.setStatus("No Chinese TTS voice — see log")
        }
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) {
                val cb = synthCallbacks.remove(utteranceId) ?: return
                main.post { cb(true) }
            }
            @Deprecated("deprecated in API 21")
            override fun onError(utteranceId: String?) { synthError(utteranceId) }
            override fun onError(utteranceId: String?, errorCode: Int) { synthError(utteranceId) }
        })
    }

    private fun synthError(utteranceId: String?) {
        val cb = synthCallbacks.remove(utteranceId) ?: return
        main.post { cb(false) }
    }

    // ------------------------------------------------------------------
    // Render TTS to a cached file, then play it on the chosen device
    // ------------------------------------------------------------------

    private fun renderToFile(text: String, attempt: Int = 0, done: (File?) -> Unit) {
        val ctx = appContext
        val engine = tts
        if (ctx == null || engine == null) { done(null); return }
        if (!ready) {
            if (attempt >= 10) {
                DumaLog.log("TTS not ready, cannot speak: $text")
                done(null)
            } else {
                main.postDelayed({ renderToFile(text, attempt + 1, done) }, 500)
            }
            return
        }
        if (!chineseOk) {
            DumaLog.log("Cannot speak Chinese — no Chinese voice: $text")
            done(null)
            return
        }
        val dir = File(ctx.cacheDir, "tts").apply { mkdirs() }
        val file = File(dir, "duma_${text.hashCode()}.wav")
        if (file.exists() && file.length() > 1000) { done(file); return }
        val uttId = "synth_${System.nanoTime()}"
        synthCallbacks[uttId] = { ok -> done(if (ok && file.length() > 1000) file else null) }
        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }
        val rc = engine.synthesizeToFile(text, params, file, uttId)
        if (rc == TextToSpeech.ERROR) {
            synthCallbacks.remove(uttId)
            DumaLog.log("TTS synthesizeToFile ERROR for: $text")
            done(null)
        }
    }

    /**
     * Hold the phone-speaker route for the whole speak sequence.
     * v0.1.1 setPreferredDevice alone was ignored on Naomi's Samsung
     * (audio still went to car Bluetooth), so v0.1.2 also switches to
     * communication mode and selects the built-in speaker as the
     * communication device — the route voice-call audio follows.
     */
    /**
     * Hold the phone-speaker route for the whole speak sequence.
     * Simultaneous: alarm stream + setPreferredDevice only; works where
     * the phone honors per-app routing (e.g. Samsung Separate app sound),
     * music untouched. Pause-all (universal): exclusive audio focus
     * pauses other apps, communication route forces phone speaker,
     * focus release resumes music. Returns false if a call is active.
     */
    private fun beginRouting(): Boolean {
        val ctx = appContext ?: return false
        if (routingHeld) return true
        val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val phone = usePhoneSpeaker(ctx)
        activePauseAll = effectivePauseAll(ctx)

        if (activePauseAll &&
            (audioManager.mode == AudioManager.MODE_IN_CALL ||
             audioManager.mode == AudioManager.MODE_IN_COMMUNICATION)) {
            DumaLog.log("Call active — Duma will not talk over it")
            return false
        }
        routingHeld = true

        if (phone && !activePauseAll) {
            // Simultaneous route: touch nothing global; music stays on car.
            activeStream = AudioManager.STREAM_ALARM
            savedCallVolume = audioManager.getStreamVolume(activeStream)
            audioManager.setStreamVolume(activeStream, audioManager.getStreamMaxVolume(activeStream), 0)
            DumaLog.log("Simultaneous route (alarm stream, preferred phone speaker)")
            return true
        }
        // Pause-all: exclusive focus pauses music/video; car output ducks.
        val gain = if (activePauseAll) AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
                   else AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
        val request = AudioFocusRequest.Builder(gain)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(if (activePauseAll) AudioAttributes.USAGE_VOICE_COMMUNICATION
                              else AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setOnAudioFocusChangeListener { }
            .build()
        focusRequest = request
        val focusResult = audioManager.requestAudioFocus(request)
        DumaLog.log("Audio focus " + (if (activePauseAll) "EXCLUSIVE (pause-all)" else "duck") +
            " result=$focusResult")

        if (!phone) return true
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val speaker = audioManager.availableCommunicationDevices
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            if (speaker != null) {
                val ok = audioManager.setCommunicationDevice(speaker)
                val now = audioManager.communicationDevice
                DumaLog.log("Communication device -> phone speaker accepted=$ok, now=${now?.productName} type=${now?.type}")
            } else {
                DumaLog.log("No built-in speaker in communication devices")
            }
        } else {
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = true
            DumaLog.log("Speakerphone forced on (legacy route)")
        }
        activeStream = AudioManager.STREAM_VOICE_CALL
        savedCallVolume = audioManager.getStreamVolume(activeStream)
        audioManager.setStreamVolume(activeStream, audioManager.getStreamMaxVolume(activeStream), 0)
        return true
    }

    private fun endRouting() {
        if (!routingHeld) return
        routingHeld = false
        val ctx = appContext ?: return
        val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        savedCallVolume?.let {
            audioManager.setStreamVolume(activeStream, it, 0)
            savedCallVolume = null
        }
        if (activePauseAll) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = false
            }
            audioManager.mode = AudioManager.MODE_NORMAL
        }
        focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        focusRequest = null
    }

    private fun playFile(file: File, done: () -> Unit) {
        val ctx = appContext ?: run { done(); return }
        val phone = usePhoneSpeaker(ctx)
        val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val mp = MediaPlayer()
        player = mp
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(if (!phone) AudioAttributes.USAGE_MEDIA else if (activePauseAll) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            if (phone) {
                val speaker = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                if (speaker != null) {
                    val ok = mp.setPreferredDevice(speaker)
                    DumaLog.log("Preferred device phone speaker accepted=$ok")
                }
            }
            mp.setDataSource(file.absolutePath)
            mp.setVolume(1.0f, 1.0f)
            mp.setOnCompletionListener {
                releasePlayer()
                done()
            }
            mp.setOnErrorListener { _, what, extra ->
                DumaLog.log("Playback error what=$what extra=$extra")
                releasePlayer()
                done()
                true
            }
            mp.prepare()
            mp.start()
            val routed = mp.routedDevice
            DumaLog.log(
                "Playing on: " + (routed?.productName?.toString() ?: "default") +
                    " (type=${routed?.type})"
            )
            val btTypes = setOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO, 26, 27) // + BLE headset/speaker
            if (phone && !activePauseAll && routed != null && routed.type in btTypes) {
                if (routeMode(ctx) == 0) {
                    learnPauseAll(ctx)
                    DumaLog.log("Auto: phone ignored separation — pause-all from next command")
                } else {
                    DumaLog.log("Simultaneous route ignored by phone (audio on Bluetooth)")
                }
            }
        } catch (e: Exception) {
            DumaLog.log("Playback failed: ${e.message}")
            releasePlayer()
            done()
        }
    }

    private fun releasePlayer() {
        try { player?.release() } catch (_: Exception) {}
        player = null
    }

    private fun speakText(text: String, done: () -> Unit) {
        renderToFile(text) { file ->
            if (file == null) done() else playFile(file, done)
        }
    }

    private fun finish() {
        endRouting()
        busy = false
        val cb = onDoneCallback
        onDoneCallback = null
        cb?.invoke()
    }

    /**
     * Speak the car wake phrase, pause, then the Chinese command.
     * [onDone] runs on the main thread when the whole sequence ends
     * (also on error, so callers can always resume listening).
     */
    fun speakCommand(context: Context, chinese: String, onDone: () -> Unit = {}) {
        init(context)
        if (busy) {
            DumaLog.log("Speaker busy, ignoring: $chinese")
            onDone()
            return
        }
        busy = true
        onDoneCallback = onDone
        if (!beginRouting()) { finish(); return }
        DumaLog.log("Speaking: ${Commands.CAR_WAKE} → $chinese")
        main.postDelayed({
        speakText(Commands.CAR_WAKE) {
            val pause = pauseMs(context).toLong()
            DumaLog.log("Car wake spoken, pausing ${pause}ms…")
            main.postDelayed({
                speakText(chinese) { finish() }
            }, pause)
        }
        }, if (activePauseAll) 600 else 350)
    }

    /** Test button: speak only 你好北鼻. */
    fun speakWakeOnly(context: Context, onDone: () -> Unit = {}) {
        init(context)
        if (busy) { onDone(); return }
        busy = true
        onDoneCallback = onDone
        if (!beginRouting()) { finish(); return }
        DumaLog.log("Speaking wake phrase only: ${Commands.CAR_WAKE}")
        main.postDelayed({ speakText(Commands.CAR_WAKE) { finish() } },
            if (activePauseAll) 600 else 350)
    }

    fun stop() {
        main.removeCallbacksAndMessages(null)
        synthCallbacks.clear()
        try { player?.stop() } catch (_: Exception) {}
        releasePlayer()
        finish()
    }
}
