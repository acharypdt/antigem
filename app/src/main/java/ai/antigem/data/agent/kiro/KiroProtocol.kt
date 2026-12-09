package ai.antigem.data.agent.kiro

import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One answer Kiro offers for a permission request (`optionId` goes back in the reply). */
data class KiroOption(val optionId: String, val name: String, val kind: String) {
    /** "allow_once", "allow_always", "reject_once" or "reject_always". */
    val isAllow get() = kind.startsWith("allow")
    val isAlways get() = kind.endsWith("always")
    val isReject get() = kind.startsWith("reject")
}

/** A server→client request Kiro waits on: a tool permission ([key] answers it through the bridge). */
data class KiroPending(
    val key: String,
    val method: String,
    val params: JsonObject,
    val sessionId: String?,
    val toolCallId: String?,
    val title: String?,
    val options: List<KiroOption>
)

/**
 * Reading Kiro's Agent Client Protocol (ACP) messages: the content blocks of a prompt/update, a tool call's state and
 * the options of a permission request. The bridge relays `session/update` notifications and
 * `session/request_permission` requests unchanged (see agy_ide_bridge/pkg/kiro).
 */
object KiroProtocol {

    /** The text inside an ACP content block (or an array of them). */
    fun contentText(content: JsonElement?): String = when (content) {
        null -> ""
        is JsonArray -> content.joinToString("") { contentText(it) }
        is JsonObject -> when (content.str("type")) {
            "text" -> content.str("text").orEmpty()
            "resource_link" -> content.str("uri").orEmpty()
            "resource" -> content.o("resource")?.let { it.str("text") ?: it.str("uri") }.orEmpty()
            else -> content.str("text").orEmpty()
        }
        is JsonPrimitive -> content.contentOrNullSafe()
        else -> ""
    }

    /** A tool call's `content` (text blocks, diffs, terminals) as the card's output text. */
    fun toolOutput(content: JsonElement?): String = when (content) {
        null -> ""
        is JsonArray -> content.mapNotNull { item ->
            val o = item as? JsonObject ?: return@mapNotNull null
            when (o.str("type")) {
                "content" -> contentText(o["content"])
                "diff" -> buildString {
                    o.str("path")?.let { append(it) }
                    val old = o.str("oldText").orEmpty()
                    val new = o.str("newText").orEmpty()
                    if (old.isNotEmpty() || new.isNotEmpty()) {
                        if (isNotEmpty()) append('\n')
                        old.lineSequence().forEach { if (it.isNotBlank()) append("- ").append(it).append('\n') }
                        new.lineSequence().forEach { if (it.isNotBlank()) append("+ ").append(it).append('\n') }
                    }
                }.trimEnd()
                "terminal" -> o.str("terminalId").orEmpty()
                else -> contentText(o)
            }
        }.filter { it.isNotBlank() }.joinToString("\n\n")
        is JsonObject -> contentText(content)
        else -> contentText(content)
    }

    /** ACP's tool kind → the app's tool type (the card's icon and colors). */
    fun toolType(kind: String?, title: String?): ToolType = when (kind?.lowercase()) {
        "execute" -> ToolType.BASH
        "read" -> ToolType.VIEW_FILE
        "edit", "delete", "move" -> ToolType.EDIT_FILE
        "search" -> ToolType.GREP_SEARCH
        "fetch" -> ToolType.READ_URL
        "think" -> ToolType.UNKNOWN
        else -> when {
            title?.contains("mcp", ignoreCase = true) == true -> ToolType.MCP
            title?.contains("grep", ignoreCase = true) == true -> ToolType.GREP_SEARCH
            title?.contains("find", ignoreCase = true) == true -> ToolType.FIND
            title?.contains("list", ignoreCase = true) == true -> ToolType.LIST_DIR
            title?.contains("web", ignoreCase = true) == true -> ToolType.SEARCH_WEB
            title?.startsWith("http", ignoreCase = true) == true -> ToolType.READ_URL
            else -> ToolType.UNKNOWN
        }
    }

    /** ACP's tool call status → the app's ("RUNNING", "SUCCESS", "FAILED", "TERMINATED"). */
    fun toolStatus(status: String?): String = when (status) {
        "completed" -> "SUCCESS"
        "failed" -> "FAILED"
        "cancelled" -> "TERMINATED"
        else -> "RUNNING"
    }

    /** One `tool_call` / `tool_call_update` from a session update (null when it has no id). */
    fun toolCall(update: JsonObject, previous: ToolCall? = null): ToolCall? {
        val id = update.str("toolCallId") ?: previous?.id ?: return null
        val title = update.str("title") ?: previous?.name
        val rawInput = update["rawInput"]
        val output = update["content"]?.let { toolOutput(it) }?.takeIf { it.isNotBlank() }
            ?: update["rawOutput"]?.let { rawOutputText(it) }?.takeIf { it.isNotBlank() }
        return ToolCall(
            id = id,
            name = title ?: "tool",
            toolType = toolType(update.str("kind"), title ?: previous?.name),
            command = rawInput?.let { rawInputText(it) } ?: previous?.command ?: title.orEmpty(),
            status = if (update.str("status") != null) toolStatus(update.str("status")) else (previous?.status ?: "RUNNING"),
            output = output ?: previous?.output.orEmpty(),
            filePath = update.a("locations").orEmpty().mapNotNull { it.obj() }.firstOrNull()?.str("path") ?: previous?.filePath,
            createdFile = previous?.createdFile == true
        )
    }

    /** A permission request frame (the bridge puts its key on the frame) as [KiroPending]. */
    fun pending(key: String?, data: JsonObject): KiroPending? {
        if (key.isNullOrBlank()) return null
        val params = data.o("params") ?: JsonObject(emptyMap())
        val tool = params.o("toolCall")
        val options = params.a("options").orEmpty().mapNotNull { item ->
            val o = item.obj() ?: return@mapNotNull null
            val optionId = o.str("optionId") ?: return@mapNotNull null
            KiroOption(optionId, o.str("name") ?: optionId, o.str("kind").orEmpty())
        }
        val sid = params.str("sessionId")
        return KiroPending(
            key = key,
            method = data.str("method") ?: "session/request_permission",
            params = params,
            sessionId = sid,
            toolCallId = tool?.str("toolCallId"),
            title = tool?.str("title"),
            options = options
        )
    }

    private fun rawInputText(raw: JsonElement): String = when (raw) {
        is JsonObject -> raw.str("command") ?: raw.str("path") ?: raw.toString()
        is JsonPrimitive -> raw.contentOrNullSafe()
        else -> raw.toString()
    }

    private fun rawOutputText(raw: JsonElement): String = when (raw) {
        is JsonObject -> raw.str("output") ?: raw.str("text") ?: raw.toString()
        is JsonPrimitive -> raw.contentOrNullSafe()
        else -> raw.toString()
    }

    private fun JsonPrimitive.contentOrNullSafe(): String = if (isString) content else content
}
