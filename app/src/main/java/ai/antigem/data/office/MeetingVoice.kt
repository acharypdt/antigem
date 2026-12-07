package ai.antigem.data.office

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * The meeting's voice: every role agent speaks with its own TTS voice. The agent's roster voice name
 * (Puck, Kore, Fenrir...) is matched against the device's installed voices when one carries that name;
 * otherwise a voice is picked deterministically from the device's English voices by the name's hash,
 * with a matching pitch/rate, so each agent sounds like itself on any phone.
 */
object MeetingVoice {

    private var tts: TextToSpeech? = null
    private val ready = CompletableDeferred<Boolean>()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    fun init(context: Context) {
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

    private fun applyVoice(engine: TextToSpeech, voiceName: String) {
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
            // some engines reject a voice change mid-queue; the pitch below still separates the agents
        }
        val h = abs(voiceName.hashCode())
        engine.setPitch(0.85f + (h % 30) / 100f)
        engine.setSpeechRate(0.95f + (h % 20) / 100f)
    }

    /** Speaks [text] in the agent's voice and waits until it finishes (or [stop] is called). */
    suspend fun speak(text: String, voiceName: String): Boolean = withContext(Dispatchers.Main) {
        val engine = tts ?: return@withContext false
        if (withTimeoutOrNull(5_000) { ready.await() } != true) return@withContext false
        applyVoice(engine, voiceName)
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

    /** Stops whatever is being spoken right now (the waiters complete so the meeting moves on). */
    fun stop() {
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
        pending.values.forEach { it.complete(Unit) }
        pending.clear()
    }
}
