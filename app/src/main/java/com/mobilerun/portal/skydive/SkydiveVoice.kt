package com.mobilerun.portal.skydive

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import android.view.textclassifier.TextClassificationManager
import android.view.textclassifier.TextLanguage
import androidx.annotation.RequiresApi
import com.google.mediapipe.tasks.audio.texttospeech.SynthesisOptions
import com.google.mediapipe.tasks.audio.texttospeech.TextToSpeech
import com.google.mediapipe.tasks.audio.texttospeech.TextToSpeechOptions
import com.google.mediapipe.tasks.audio.texttospeech.TtsStream
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import android.speech.tts.TextToSpeech as SystemTts

/**
 * Reads ChatGPT's replies aloud on its own thread with user-configurable voice, rate, pitch,
 * and on/off toggle (v1.0.4). Note: OpenAI's live cloud call voice streams separately over WebRTC.
 */
@RequiresApi(Build.VERSION_CODES.R)
internal class SkydiveVoice(context: Context, private val speaking: (Boolean) -> Unit) {
    data class VoiceOption(val id: String, val label: String)

    private val app = context.applicationContext
    private val replies = SpokenReplies()
    private val lock = Object()
    private val audio = app.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(attributes)
        .build()
    @Volatile private var closed = false
    @Volatile private var stream: TtsStream? = null
    @Volatile private var track: AudioTrack? = null
    @Volatile private var system: SystemTts? = null
    private var phonon: TextToSpeech? = null
    private var phononFailed = false
    private var systemFailed = false

    init {
        thread(name = "SkydiveVoice", isDaemon = true) { run() }
    }

    fun say(text: String) {
        if (!SkydiveState.ttsEnabled(app)) return
        if (closed || !replies.offer(text, System.nanoTime())) return
        synchronized(lock) { lock.notifyAll() }
    }

    fun hush() {
        if (closed) return
        replies.clear()
        stream?.cancel()
        track?.let { runCatching { it.pause(); it.flush() } }
        system?.let { runCatching { it.stop() } }
    }

    fun close() {
        closed = true
        replies.clear()
        stream?.cancel()
        track?.let { runCatching { it.pause(); it.flush() } }
        system?.let { runCatching { it.stop(); it.shutdown() } }
        synchronized(lock) { lock.notifyAll() }
    }

    private fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        try {
            loadPhonon()
            while (!closed) {
                var reply = awaitNext() ?: break
                if (!SkydiveState.ttsEnabled(app)) continue
                speaking(true)
                audio?.requestAudioFocus(focus)
                while (!closed && SkydiveState.ttsEnabled(app)) {
                    speak(reply)
                    reply = replies.next() ?: run { Thread.sleep(TAIL_MS); replies.next() } ?: break
                }
                audio?.abandonAudioFocusRequest(focus)
                speaking(false)
            }
        } catch (_: InterruptedException) {
        } finally {
            runCatching { phonon?.close() }
            phonon = null
            system?.let { runCatching { it.stop(); it.shutdown() } }
            system = null
            runCatching { audio?.abandonAudioFocusRequest(focus) }
        }
    }

    private fun awaitNext(): SpokenReplies.Reply? {
        synchronized(lock) {
            while (!closed) {
                replies.next()?.let { return it }
                lock.wait()
            }
        }
        return null
    }

    private fun speak(reply: SpokenReplies.Reply) {
        val text = reply.text
        val turn = reply.generation
        val preferredVoice = SkydiveState.ttsVoiceName(app)
        val language = languageOf(text)
        val isZhText = language?.language == "zh"
        // For Chinese replies or when user picked a system voice, use system TTS (never Phonon English).
        if (preferredVoice.isEmpty() && !isZhText) {
            loadPhonon()
            val p = phonon
            if (p != null && ReplyLanguage.forPhonon(language, text)) {
                val ok = runCatching { speakPhonon(p, text, turn) }
                    .onFailure { if (live(turn)) Log.w(TAG, "Phonon failed: ${it.message}") }
                    .isSuccess
                if (!ok && live(turn)) speakSystem(text, language, turn)
                if (!closed && replies.generation != turn) Log.d(TAG, "Stopped: ChatGPT moved on")
                return
            }
        }
        speakSystem(text, language, turn)
        if (!closed && replies.generation != turn) Log.d(TAG, "Stopped: ChatGPT moved on")
    }

    private fun live(turn: Int) = !closed && replies.generation == turn

    private fun loadPhonon() {
        if (phonon != null || phononFailed || closed || !PhononModel.ready(app)) return
        val started = SystemClock.elapsedRealtime()
        phonon = try {
            val base = BaseOptions.builder()
                .setModelAssetPath(PhononModel.file(app).absolutePath)
                .setDelegate(Delegate.CPU)
                .build()
            val cache = File(app.cacheDir, "phonon").apply { mkdirs() }
            TextToSpeech.create(TextToSpeechOptions(base, PhononModel.VOICE, "en-US", 1.0f, 0, cache.absolutePath))
        } catch (e: Throwable) {
            phononFailed = true
            Log.w(TAG, "Phonon unavailable: ${e.message}")
            null
        }
        if (phonon != null) Log.i(TAG, "Phonon loaded in ${SystemClock.elapsedRealtime() - started} ms")
    }

    private fun speakPhonon(p: TextToSpeech, text: String, turn: Int) {
        val started = SystemClock.elapsedRealtime()
        val s = p.openStream(text, SynthesisOptions(), true)
        stream = s
        var out: AudioTrack? = null
        var frames = 0L
        var synthMs = 0L
        try {
            while (live(turn)) {
                val before = SystemClock.elapsedRealtime()
                val chunk = s.readNext() ?: break
                synthMs += SystemClock.elapsedRealtime() - before
                val samples = chunk.samples
                if (samples.isEmpty()) continue
                val t = out ?: newTrack(chunk.sampleRateHz).also {
                    out = it
                    track = it
                    it.play()
                    Log.d(TAG, "First audio after ${SystemClock.elapsedRealtime() - started} ms")
                }
                t.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING)
                frames += samples.size
            }
            out?.let { t ->
                drain(t, frames, turn)
                if (live(turn)) Log.d(TAG, "Phonon: ${frames * 1000 / t.sampleRate} ms of speech, synthesis $synthMs ms")
            }
        } finally {
            stream = null
            runCatching { s.close() }
            out?.let {
                track = null
                if (!live(turn)) runCatching { it.pause(); it.flush() }
                runCatching { it.stop() }
                it.release()
            }
        }
    }

    private fun newTrack(rate: Int): AudioTrack {
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        val roomy = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        val track = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build())
            .setBufferSizeInBytes(maxOf(min * 2, if (roomy) rate * 4 * 2 else rate / 5 * 4))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) track.setStartThresholdInFrames(rate / 10)
        return track
    }

    private fun drain(t: AudioTrack, frames: Long, turn: Int) {
        val deadline = SystemClock.elapsedRealtime() + frames * 1000 / t.sampleRate + 1_000
        while (live(turn) && t.playbackHeadPosition.toLong() < frames && SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(20)
        }
    }

    private fun speakSystem(text: String, language: Locale?, turn: Int) {
        if (systemFailed) return
        val tts = system ?: openSystem() ?: return
        applyUserVoice(tts, language, SkydiveState.ttsVoiceName(app))
        tts.setSpeechRate(SkydiveState.ttsRate(app))
        tts.setPitch(SkydiveState.ttsPitch(app))
        val done = CountDownLatch(1)
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) = done.countDown()
            override fun onStop(utteranceId: String?, interrupted: Boolean) = done.countDown()
            override fun onError(utteranceId: String?, errorCode: Int) = done.countDown()
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = done.countDown()
        })
        if (!live(turn) || tts.speak(text, SystemTts.QUEUE_FLUSH, null, UUID.randomUUID().toString()) != SystemTts.SUCCESS) return
        if (!live(turn)) tts.stop()
        done.await(5_000L + text.length * 150L, TimeUnit.MILLISECONDS)
    }

    private fun languageOf(text: String): Locale? {
        // Guard short Chinese replies (e.g. "好的") so TextClassifier never misroutes them to Korean/Japanese.
        val hasCjk = text.any { it in '\u4E00'..'\u9FFF' }
        val hasHangul = text.any { it in '\uAC00'..'\uD7AF' || it in '\u1100'..'\u11FF' }
        val hasKana = text.any { it in '\u3040'..'\u30FF' }
        if (hasCjk && !hasHangul && !hasKana) return Locale.SIMPLIFIED_CHINESE

        val guesses = runCatching {
            val classifier = app.getSystemService(TextClassificationManager::class.java)?.textClassifier
            val result = classifier?.detectLanguage(TextLanguage.Request.Builder(text).build())
            (0 until (result?.localeHypothesisCount ?: 0)).map { i ->
                result!!.getLocale(i).let { it.toLocale() to result.getConfidenceScore(it) }
            }
        }.getOrDefault(emptyList())
        return ReplyLanguage.pick(guesses, text)
    }

    private fun openSystem(): SystemTts? {
        val ready = CountDownLatch(1)
        var ok = false
        val tts = try {
            SystemTts(app) { status ->
                ok = status == SystemTts.SUCCESS
                ready.countDown()
            }
        } catch (e: RuntimeException) {
            systemFailed = true
            Log.w(TAG, "System voice unavailable: ${e.message}")
            return null
        }
        if (!ready.await(5, TimeUnit.SECONDS) || !ok) {
            systemFailed = true
            tts.shutdown()
            Log.w(TAG, "System voice didn't start")
            return null
        }
        tts.setAudioAttributes(attributes)
        system = tts
        return tts
    }

    companion object {
        private const val TAG = "SkydiveVoice"
        private const val TAIL_MS = 300L

        private fun applyUserVoice(tts: SystemTts, language: Locale?, chosenName: String) {
            if (chosenName.isNotEmpty()) {
                val chosen = runCatching { tts.voices?.firstOrNull { it.name == chosenName } }.getOrNull()
                if (chosen != null) {
                    val replyLang = language?.language
                    val voiceLang = chosen.locale?.language
                    val sameLang = replyLang == null || voiceLang == replyLang ||
                        (replyLang == "zh" && voiceLang == "cmn")
                    if (sameLang) {
                        tts.voice = chosen
                        Log.d(TAG, "System voice chosen=${chosen.name} (${chosen.locale.toLanguageTag()})")
                        return
                    }
                    Log.w(TAG, "Voice mismatch blocked: chosen=${chosen.name} ($voiceLang) vs reply=$replyLang; falling back")
                }
            }
            if (language != null && tts.isLanguageAvailable(language) >= SystemTts.LANG_AVAILABLE) {
                tts.setLanguage(language)
                Log.d(TAG, "System voice auto=${language.toLanguageTag()}")
            } else {
                tts.defaultVoice?.let { tts.voice = it }
            }
        }

        /** Enumerates installed Chinese TTS voices only so foreign voices (e.g. Korean) cannot be picked by mistake. */
        fun listSystemVoicesAsync(context: Context, onReady: (List<VoiceOption>) -> Unit) {
            val app = context.applicationContext
            thread(name = "ListVoices", isDaemon = true) {
                val options = mutableListOf(VoiceOption("", "自动（跟随回复语言，推荐中文）"))
                var tts: SystemTts? = null
                try {
                    val latch = CountDownLatch(1)
                    var ok = false
                    tts = SystemTts(app) { s -> ok = s == SystemTts.SUCCESS; latch.countDown() }
                    if (latch.await(5, TimeUnit.SECONDS) && ok) {
                        val all = runCatching { tts?.voices?.toList().orEmpty() }.getOrDefault(emptyList())
                        val zhVoices = all
                            .filter { it.locale != null && (it.locale.language == "zh" || it.locale.language == "cmn") }
                            .sortedWith(
                                compareBy<android.speech.tts.Voice>(
                                    { if (it.locale.country.equals("CN", ignoreCase = true)) 0 else 1 },
                                    { it.isNetworkConnectionRequired },
                                    { it.locale.toLanguageTag() },
                                    { it.name },
                                ),
                            )
                        for (v in zhVoices.take(40)) {
                            val tag = if (v.isNetworkConnectionRequired) "在线" else "本地"
                            val display = "${v.locale.displayName} · ${v.name.substringAfterLast('-')} [$tag]"
                            options += VoiceOption(v.name, display)
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    runCatching { tts?.stop(); tts?.shutdown() }
                }
                onReady(options)
            }
        }

        /** Plays a short sample using the currently selected local voice, rate, and pitch. */
        fun previewVoiceAsync(context: Context, sampleText: String) {
            val app = context.applicationContext
            thread(name = "PreviewVoice", isDaemon = true) {
                var tts: SystemTts? = null
                try {
                    val latch = CountDownLatch(1)
                    var ok = false
                    tts = SystemTts(app) { s -> ok = s == SystemTts.SUCCESS; latch.countDown() }
                    if (latch.await(5, TimeUnit.SECONDS) && ok) {
                        val done = CountDownLatch(1)
                        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(id: String?) = Unit
                            override fun onDone(id: String?) = done.countDown()
                            override fun onStop(id: String?, interrupted: Boolean) = done.countDown()
                            override fun onError(id: String?, errorCode: Int) = done.countDown()
                            @Deprecated("Deprecated in Java")
                            override fun onError(id: String?) = done.countDown()
                        })
                        applyUserVoice(tts, Locale.SIMPLIFIED_CHINESE, SkydiveState.ttsVoiceName(app))
                        tts.setSpeechRate(SkydiveState.ttsRate(app))
                        tts.setPitch(SkydiveState.ttsPitch(app))
                        tts.speak(sampleText, SystemTts.QUEUE_FLUSH, null, "preview")
                        done.await(8, TimeUnit.SECONDS)
                    }
                } catch (_: Throwable) {
                } finally {
                    runCatching { tts?.stop(); tts?.shutdown() }
                }
            }
        }
    }
}
