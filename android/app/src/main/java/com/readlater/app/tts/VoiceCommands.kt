package com.readlater.app.tts

import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/** What the listener heard, reduced to something the player can do. */
enum class VoiceCommand { HIGHLIGHT, NEXT_ARTICLE, BACK, FORWARD, PAUSE, RESUME }

/**
 * One-shot voice command capture for the headset triple-tap: a beep, a few
 * seconds of listening through the platform speech recognizer, then [onResult]
 * with the command heard (null for nothing usable). Main thread only — the
 * SpeechRecognizer API requires it.
 *
 * While listening it asks for the headset's own microphone (Bluetooth SCO /
 * LE audio) where Android allows it, since the phone is usually in a pocket;
 * otherwise the phone's microphone is used.
 */
class VoiceCommands(private val context: Context) {

    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var onResult: ((VoiceCommand?, String?) -> Unit)? = null
    private var routedToHeadset = false

    val listening get() = recognizer != null

    fun available(): Boolean = SpeechRecognizer.isRecognitionAvailable(context)

    fun listen(onResult: (VoiceCommand?, String?) -> Unit) {
        cancel()
        this.onResult = onResult
        routeToHeadsetMic()
        beep(ToneGenerator.TONE_PROP_BEEP)
        // Let the beep finish (and the headset mic link come up) before
        // listening, so the recognizer neither hears the beep nor clips the
        // first word.
        main.postDelayed({ start() }, if (routedToHeadset) 600L else 250L)
    }

    fun cancel() {
        main.removeCallbacksAndMessages(null)
        recognizer?.let { runCatching { it.cancel() }; runCatching { it.destroy() } }
        recognizer = null
        releaseHeadsetMic()
        onResult = null
    }

    private fun start() {
        val sr = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull()
        if (sr == null) { finish(null, null); return }
        recognizer = sr
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                val heard = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                val cmd = heard.firstNotNullOfOrNull { parse(it) }
                finish(cmd, heard.firstOrNull())
            }
            override fun onError(error: Int) = finish(null, null)
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            // Commands are a word or two: stop soon after the speaker does.
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 800L)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 800L)
        runCatching { sr.startListening(intent) }.onFailure { finish(null, null) }
        // A recognizer that never answers mustn't leave playback paused for good.
        main.postDelayed({ if (recognizer === sr) finish(null, null) }, 10_000L)
    }

    private fun finish(cmd: VoiceCommand?, heard: String?) {
        val cb = onResult
        main.removeCallbacksAndMessages(null)
        // Not destroyed from inside its own callback: on the next loop turn.
        recognizer?.let { r -> main.post { runCatching { r.destroy() } } }
        recognizer = null
        releaseHeadsetMic()
        onResult = null
        if (cmd == null) beep(ToneGenerator.TONE_PROP_NACK)
        cb?.invoke(cmd, heard)
    }

    // ------------------------------------------------------------ headset mic

    private val audio get() = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private fun routeToHeadsetMic() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val am = audio
        val headset = am.availableCommunicationDevices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
        } ?: return
        routedToHeadset = runCatching { am.setCommunicationDevice(headset) }.getOrDefault(false)
    }

    private fun releaseHeadsetMic() {
        if (!routedToHeadset || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        routedToHeadset = false
        runCatching { audio.clearCommunicationDevice() }
    }

    private fun beep(tone: Int) {
        runCatching {
            val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 70)
            tg.startTone(tone, 150)
            main.postDelayed({ tg.release() }, 400L)
        }
    }

    companion object {
        /** Map a transcript to a command. Loose on purpose: recognizers hear
         *  "highlight" as "high light", "next article" as "next artical", and so on. */
        fun parse(said: String): VoiceCommand? {
            val s = said.lowercase().replace(Regex("[^a-z ]"), " ").replace(Regex("\\s+"), " ").trim()
            if (s.isEmpty()) return null
            return when {
                Regex("\\bhigh ?light|\\bsave (that|this|it)\\b|\\bmark (that|this|it)\\b").containsMatchIn(s) ->
                    VoiceCommand.HIGHLIGHT
                Regex("\\b(next|skip)( the)? (article|artic|story|episode|one)\\b|\\bskip (it|this|that)\\b").containsMatchIn(s) ->
                    VoiceCommand.NEXT_ARTICLE
                Regex("\\b(go )?back\\b|\\brewind\\b|\\bprevious\\b").containsMatchIn(s) -> VoiceCommand.BACK
                Regex("\\b(go )?forward\\b|\\bahead\\b|\\bnext( paragraph)?$").containsMatchIn(s) -> VoiceCommand.FORWARD
                Regex("\\b(pause|stop|wait|hold on)\\b").containsMatchIn(s) -> VoiceCommand.PAUSE
                Regex("\\b(play|resume|continue|go on|keep going)\\b").containsMatchIn(s) -> VoiceCommand.RESUME
                else -> null
            }
        }
    }
}
