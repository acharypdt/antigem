package ai.antigem.data.agent.kiro

import android.content.Context
import ai.antigem.domain.model.ChatMessage
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * A Kiro chat as the app keeps it. Kiro's Agent Client Protocol names a chat by its own session id
 * ([sessionId]) but cannot list sessions, so the app remembers the chats itself (and their messages) here.
 * [sessionId] is blank until the first message creates the ACP session.
 */
@Serializable
data class KiroChat(
    val id: String,
    val title: String = "New Chat",
    val sessionId: String = "",
    val modelId: String = "",
    /** The folder the ACP session runs in (its `cwd`); blank = the open project. */
    val workspace: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val archived: Boolean = false,
    val messages: List<ChatMessage> = emptyList()
)

/** Kiro chats, one JSON file each in the app's private files (nothing leaves the phone). */
class KiroChatStore(context: Context) {
    private val dir = File(context.applicationContext.filesDir, "kiro_chats").apply { mkdirs() }
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun file(id: String) = File(dir, id.replace(Regex("[^A-Za-z0-9_.-]"), "_") + ".json")

    fun list(): List<KiroChat> = dir.listFiles { f -> f.name.endsWith(".json") }.orEmpty()
        .mapNotNull { f -> runCatching { json.decodeFromString(KiroChat.serializer(), f.readText()) }.getOrNull() }
        .sortedByDescending { it.updatedAt }

    fun load(id: String): KiroChat? = file(id).takeIf { it.isFile }?.let { f ->
        runCatching { json.decodeFromString(KiroChat.serializer(), f.readText()) }.getOrNull()
    }

    fun save(chat: KiroChat) {
        val f = file(chat.id)
        val tmp = File(f.path + ".tmp")
        tmp.writeText(json.encodeToString(KiroChat.serializer(), chat))
        tmp.renameTo(f)
    }

    fun delete(id: String) {
        file(id).delete()
    }
}
