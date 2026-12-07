package ai.antigem.data.office

import android.content.Context
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * The meeting's voices. Each agent speaks with its own voice:
 * 1) an online voice (Google's text-to-speech, no key needed) — clear and human, per-agent language
 *    (en / en-GB) and pitch derived from the agent's roster voice name, played back in reply-sized chunks;
 * 2) the device text-to-speech as fallback when offline or the online voice fails — there the agent's
 *    roster voice name picks (or deterministically chooses) an installed voice, with matching pitch/rate.
 * Spoken text is cleaned of markdown first; the transcript always keeps the agent's full written reply.
 */
object MeetingVoice {

    private var appContext: Context? = null
    private var tts: TextToSpeech? = null
    private var player: MediaPlayer? = null
    private val ready = CompletableDeferred<Boolean>()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    @Volatile
    private var onlineDone: CompletableDeferred<Unit>? = null
    @Volatile
    private var stopped = false

    fun init(context: Context) {
        appContext = context.applicationContext
        if (tts != null) return
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) {
                        id?.let { pending.remove(it)?.complete(Unit) }
                    }

                    @Deprecated("deprecated in Java")
                    override fun onError(id: String?) {
                        id?.let { pending.remove(it)?.complete(Unit) }
                    }

                    override fun onError(id: String?, code: Int) {
                        id?.let { pending.remove(it)?.complete(Unit) }
                    }
                })
                ready.complete(true)
            } else {
                ready.complete(false)
            }
        }
    }

    /** The agent's character from its roster voice name: online language + playback pitch. */
    private fun langFor(voiceName: String): String = when (abs(voiceName.hashCode()) % 3) {
        0 -> "en"
        1 -> "en-GB"
        else -> "en-AU"
    }

    private fun pitchFor(voiceName: String): Float = 0.88f + (abs(voiceName.hashCode()) % 24) / 100f

    /** Markdown/URLs out, whitespace collapsed — what a person would actually say. */
    private fun cleanForSpeech(raw: String): String {
        var t = raw.replace(Regex("https?://\\S+"), " link ")
        t = t.replace("**", "").replace("__", "").replace("`", "")
        t = t.replace(Regex("^#{1,6}\\s*", RegexOption.MULTILINE), "")
        t = t.replace(Regex("\\s+"), " ").trim()
        return t
    }

    /** The spoken version stops at a sentence end near [max] chars; the transcript keeps everything. */
    private fun truncateForSpeech(t: String, max: Int = 700): String {
        if (t.length <= max) return t
        val cut = t.lastIndexOfAny(charArrayOf('.', '!', '?'), startIndex = max)
        return if (cut > 200) t.substring(0, cut + 1) else t.take(max)
    }

    private fun chunksOf(t: String, maxChunk: Int = 180): List<String> {
        val sentences = t.split(Regex("(?<=[.!?])\\s+")).map { it.trim() }.filter { it.isNotBlank() }
        val out = mutableListOf<String>()
        var cur = ""
        fun flush() {
            if (cur.isNotBlank()) {
                out += cur
                cur = ""
            }
        }
        for (sentence in sentences) {
            if (sentence.length > maxChunk) {
                flush()
                var part = ""
                for (word in sentence.split(" ")) {
                    val joined = if (part.isBlank()) word else "$part $word"
                    if (joined.length <= maxChunk) {
                        part = joined
                    } else {
                        if (part.isNotBlank()) out += part
                        part = word.take(maxChunk)
                    }
                }
                cur = part
            } else {
                val joined = if (cur.isBlank()) sentence else "$cur $sentence"
                if (joined.length <= maxChunk) {
                    cur = joined
                } else {
                    flush()
                    cur = sentence
                }
            }
        }
        flush()
        return out.ifEmpty { listOf(t.take(maxChunk)) }
    }

    private fun speedFor(voiceName: String): Float = 0.9f + (abs(voiceName.hashCode()) % 3) * 0.1f

    private fun downloadChunk(text: String, lang: String, speed: Float): ByteArray? {
        val q = URLEncoder.encode(text, "UTF-8")
        val speedParam = if (speed != 1.0f) "&ttsspeed=$speed" else ""
        val conn = (URL("https://translate.google.com/translate_tts?ie=UTF-8&client=tw-ob&q=$q&tl=$lang$speedParam")
            .openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 20_000
            setRequestProperty("User-Agent", "Mozilla/5.0 (Android 16; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36")
        }
        return try {
            if (conn.responseCode == 200) conn.inputStream.readBytes().takeIf { it.isNotEmpty() } else null
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    /** Plays mp3 [bytes] at [pitch], waiting for the end (or [stop]). */
    private suspend fun playBytes(bytes: ByteArray, pitch: Float): Boolean = withContext(Dispatchers.Main) {
        val ctx = appContext ?: return@withContext false
        val file = File(ctx.cacheDir, "meeting-tts.mp3")
        try {
            file.writeBytes(bytes)
        } catch (_: Exception) {
            return@withContext false
        }
        val mp = MediaPlayer()
        player = mp
        val done = CompletableDeferred<Unit>()
        onlineDone = done
        try {
            mp.setDataSource(file.absolutePath)
            mp.setOnCompletionListener { done.complete(Unit) }
            mp.setOnErrorListener { _, _, _ -> done.complete(Unit); true }
            try {
                mp.playbackParams = mp.playbackParams.setPitch(pitch)
            } catch (_: Exception) {
            }
            mp.prepare()
            mp.start()
            withTimeoutOrNull(120_000) { done.await() } != null
        } catch (_: Exception) {
            false
        } finally {
            runCatching { mp.release() }
            if (player === mp) player = null
            if (onlineDone === done) onlineDone = null
        }
    }

    private fun applyDeviceVoice(engine: TextToSpeech, voiceName: String) {
        val voices = engine.voices?.toList().orEmpty()
        if (voices.isEmpty()) return
        val english = voices.filter { it.locale?.language == "en" }.ifEmpty { voices }
        val byName = voiceName.takeIf { it.isNotBlank() }?.let { wanted ->
            english.firstOrNull { it.name.contains(wanted, ignoreCase = true) }
        }
        val picked = byName ?: english[abs(voiceName.hashCode()) % english.size]
        try {
            engine.voice = picked
        } catch (_: Exception) {
        }
        val h = abs(voiceName.hashCode())
        engine.setPitch(0.85f + (h % 30) / 100f)
        engine.setSpeechRate(0.95f + (h % 20) / 100f)
    }

    private suspend fun speakOnDevice(text: String, voiceName: String): Boolean = withContext(Dispatchers.Main) {
        val engine = tts ?: return@withContext false
        if (withTimeoutOrNull(5_000) { ready.await() } != true) return@withContext false
        applyDeviceVoice(engine, voiceName)
        val id = UUID.randomUUID().toString()
        val done = CompletableDeferred<Unit>()
        pending[id] = done
        val result = engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
        if (result != TextToSpeech.SUCCESS) {
            pending.remove(id)
            return@withContext false
        }
        val timeoutMs = (5_000L + text.length * 120L).coerceAtMost(120_000L)
        withTimeoutOrNull(timeoutMs) { done.await() } != null
    }

    /**
     * Speaks [rawText] in the agent's voice (online first, device fallback) and waits until done.
     * Returns false only when neither could speak it.
     */
    suspend fun speak(rawText: String, voiceName: String): Boolean {
        val text = truncateForSpeech(cleanForSpeech(rawText))
        if (text.isBlank()) return false
        // Online voice, chunk by chunk (each chunk a few seconds of speech).
        val lang = langFor(voiceName)
        val pitch = pitchFor(voiceName)
        val speed = speedFor(voiceName)
        stopped = false
        val chunks = chunksOf(text)
        var spokenChunks = 0
        var onlineOk = true
        for ((index, chunk) in chunks.withIndex()) {
            if (stopped) return true
            val bytes = withContext(Dispatchers.IO) { downloadChunk(chunk, lang, speed) }
            if (bytes == null || !playBytes(bytes, pitch)) {
                onlineOk = false
                spokenChunks = index
                break
            }
            spokenChunks = index + 1
        }
        if (onlineOk || stopped) return true
        // Only the part that never got spoken goes to the device voice (no repeats).
        val remaining = chunks.drop(spokenChunks).joinToString(" ")
        return remaining.isBlank() || speakOnDevice(remaining, voiceName)
    }

    /** Stops whatever is being spoken right now (the waiters complete so the meeting moves on). */
    fun stop() {
        stopped = true
        try {
            player?.stop()
        } catch (_: Exception) {
        }
        onlineDone?.complete(Unit)
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
        pending.values.forEach { it.complete(Unit) }
        pending.clear()
    }
}
