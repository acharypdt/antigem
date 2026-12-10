package ai.antigem.data.agent.kiro

import ai.antigem.data.agent.opencode.bool
import ai.antigem.data.agent.opencode.long
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyBridgeService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

val KiroJson = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true; isLenient = true }

/** Kiro is turned off on the bridge, or the bridge has no Kiro support yet. */
class KiroUnavailableException(message: String, val disabled: Boolean = false, val outdated: Boolean = false) : Exception(message)

/** An error Kiro answered (a JSON-RPC error), or the bridge could not reach Kiro at all ([unavailable]). */
class KiroRpcException(message: String, val code: Int? = null, val unavailable: Boolean = false) : Exception(message)

@Serializable
data class KiroStatus(
    val success: Boolean = false,
    val installed: Boolean = false,
    val running: Boolean = false,
    val starting: Boolean = false,
    val binary: String? = null,
    val version: String? = null,
    val container: String? = null,
    val api_key_set: Boolean = false,
    /** Kiro runs in AntiGem's own environment (Termux), where its Linux build usually cannot start. */
    val termux_native: Boolean = false,
    val error: String? = null,
    val logs: List<String>? = null,
    val uptime_seconds: Long? = null
)

/** An install / update / login of Kiro running on the bridge (its log grows while it runs). */
@Serializable
data class KiroCliJob(
    val kind: String = "",
    val running: Boolean = false,
    val exit_code: Int? = null,
    val log: String = "",
    /** The device-flow sign-in link and code `kiro-cli login --use-device-flow` printed, for a phone with no browser. */
    val login_url: String = "",
    val login_code: String = ""
)

@Serializable
private data class KiroCliJobResponse(val success: Boolean = false, val error: String? = null, val job: KiroCliJob? = null)

@Serializable
private data class KiroSimpleResponse(val success: Boolean = false, val error: String? = null)

/** How Kiro signs in: an API key saved in the app, or the account `kiro-cli login` saved on the machine. */
@Serializable
data class KiroAuth(
    val success: Boolean = false,
    val api_key_set: Boolean = false,
    val mode: String = "kiro_login",
    val error: String? = null
)

/** One ACP answer: its result and the bridge event sequence at which it was taken (see [loadBarrier]). */
data class KiroCall(val result: JsonElement, val seq: Long?)

/** One frame of the bridge's Kiro event stream (see the bridge's pkg/kiro). */
sealed class KiroSocketEvent {
    data object Opened : KiroSocketEvent()
    /** `bridge_state` (attached / spawned / exited) or `bridge_line` (one ACP notification or request). */
    data class Frame(val frame: JsonObject) : KiroSocketEvent()
    data class Closed(val error: String?, val disabled: Boolean = false, val outdated: Boolean = false) : KiroSocketEvent()
}

/**
 * Talks to the bridge's `/api/kiro/` endpoints. The bridge runs one `kiro-cli acp` (the Agent Client Protocol, the
 * same JSON-RPC protocol ACP editors use) for every Kiro chat: [rpc] calls one of its methods, [events] follows every
 * notification and request it sends, and [reply] answers a request (a tool approval).
 */
class KiroBridgeClient(private val bridge: AgyBridgeService = AgyBridgeService.instance) {
    private val jsonType = "application/json".toMediaType()

    private fun url(path: String) = AuthPreferences.currentBridgeHttpUrl.trimEnd('/') + "/api/kiro" + path

    /** Kiro may take a while to start in the container on a phone (the bridge waits up to 60 s). */
    private val client by lazy { bridge.client.newBuilder().readTimeout(150, TimeUnit.SECONDS).build() }

    private suspend fun execute(request: Request): String = withContext(Dispatchers.IO) {
        client.newCall(request).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            val isJson = text.trimStart().let { it.startsWith("{") || it.startsWith("[") }
            if (resp.code == 404 && !isJson) throw KiroUnavailableException("This server has no Kiro support yet. Update and restart the server.", outdated = true)
            if (resp.code == 503 && text.contains("\"disabled\":true")) {
                throw KiroUnavailableException("The server was started with Kiro turned off. Restart it to use Kiro.", disabled = true)
            }
            if (!resp.isSuccessful && !isJson) error(text.trim().take(200).ifBlank { "HTTP ${resp.code}" })
            text
        }
    }

    private fun post(path: String, body: JsonElement) =
        Request.Builder().url(url(path)).post(KiroJson.encodeToString(JsonElement.serializer(), body).toRequestBody(jsonType)).build()

    // ---- ACP (relayed)

    /** Calls one ACP method; its result (JsonNull when it has none) and the bridge's event sequence then. */
    suspend fun rpc(method: String, params: JsonElement? = null, timeoutMs: Long? = null): Result<KiroCall> = runCatching {
        val body = buildJsonObject {
            put("method", method)
            put("params", params ?: JsonObject(emptyMap()))
            timeoutMs?.let { put("timeout_ms", it) }
        }
        val o = KiroJson.parseToJsonElement(execute(post("/rpc", body))).obj() ?: error("bad answer from the server")
        if (o.bool("success") != true) {
            throw KiroRpcException(
                o.str("error")?.take(400) ?: "Kiro did not answer",
                code = o.long("code")?.toInt(),
                unavailable = o.bool("kiro_unavailable") == true
            )
        }
        KiroCall(o["result"] ?: JsonNull, o.long("seq"))
    }

    /** Sends an ACP notification (e.g. `session/cancel`). */
    suspend fun notify(method: String, params: JsonElement): Result<Unit> = rpc(method, params).map { }

    /**
     * A scratch `session/new` answer. Kiro lists its models only inside a session (V3: `configOptions`, older:
     * `models`), so this is how the picker fills before a chat starts. The bridge keeps the one it made.
     */
    suspend fun models(): Result<JsonElement> = runCatching {
        val o = KiroJson.parseToJsonElement(execute(post("/models", JsonObject(emptyMap())))).obj()
            ?: error("bad answer from the server")
        if (o.bool("success") != true) {
            throw KiroRpcException(
                o.str("error")?.take(400) ?: "Kiro did not list its models",
                code = o.long("code")?.toInt(),
                unavailable = o.bool("kiro_unavailable") == true
            )
        }
        o["result"] ?: JsonNull
    }

    /** Answers a waiting request (a tool approval) with [result]. */
    suspend fun reply(key: String, result: JsonElement): Result<Unit> = runCatching {
        val o = KiroJson.parseToJsonElement(execute(post("/requests/$key/reply", buildJsonObject { put("result", result) }))).obj()
        if (o.bool("success") != true) error(o.str("error") ?: "Kiro did not take the answer")
    }

    /** Refuses a waiting request (the ACP `cancelled` outcome, sent as an error result when [error] is true). */
    suspend fun cancelRequest(key: String): Result<Unit> = runCatching {
        val body = buildJsonObject {
            put("result", buildJsonObject {
                put("outcome", buildJsonObject { put("outcome", "cancelled") })
            })
        }
        val o = KiroJson.parseToJsonElement(execute(post("/requests/$key/reply", body))).obj()
        if (o.bool("success") != true) error(o.str("error") ?: "Kiro did not take the answer")
    }

    /**
     * Kiro's live events (every chat) from bridge sequence number [since] on (-1: only new ones). The flow ends when
     * the socket closes; the caller reconnects with the last sequence number it saw.
     */
    fun events(since: Long): Flow<KiroSocketEvent> = callbackFlow {
        val wsUrl = url("/ws?since=$since").replaceFirst("http", "ws")
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                trySend(KiroSocketEvent.Opened)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching { KiroJson.parseToJsonElement(text).obj() }.getOrNull()?.let { trySend(KiroSocketEvent.Frame(it)) }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                trySend(KiroSocketEvent.Closed(null))
                close()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val body = runCatching { response?.peekBody(4096)?.string() }.getOrNull().orEmpty()
                trySend(
                    KiroSocketEvent.Closed(
                        t.message ?: "connection failed",
                        disabled = response?.code == 503 && body.contains("\"disabled\":true"),
                        outdated = response?.code == 404
                    )
                )
                close()
            }
        }
        val ws = bridge.wsClient.newWebSocket(Request.Builder().url(wsUrl).build(), listener)
        awaitClose { ws.close(1000, null) }
        // never drop a frame: a lost turn end would leave the chat running forever
    }.buffer(Channel.UNLIMITED)

    // ---- bridge endpoints

    suspend fun status(): Result<KiroStatus> = runCatching {
        KiroJson.decodeFromString<KiroStatus>(execute(Request.Builder().url(url("/status")).get().build()))
    }

    suspend fun restart(): Result<Unit> = runCatching {
        val r = KiroJson.decodeFromString<KiroSimpleResponse>(execute(post("/restart", JsonObject(emptyMap()))))
        if (!r.success) error(r.error ?: "Kiro did not restart")
    }

    /** Starts installing ("install"), updating ("update") or signing in ("login") on the server. */
    suspend fun startCliJob(action: String): Result<KiroCliJob> = runCatching {
        val r = KiroJson.decodeFromString<KiroCliJobResponse>(execute(post("/cli/$action", JsonObject(emptyMap()))))
        if (!r.success) error(r.error ?: "Could not start the $action")
        r.job ?: KiroCliJob(kind = action, running = true)
    }

    suspend fun cliJob(): Result<KiroCliJob?> = runCatching {
        KiroJson.decodeFromString<KiroCliJobResponse>(execute(Request.Builder().url(url("/cli/job")).get().build())).job
    }

    suspend fun auth(): Result<KiroAuth> = runCatching {
        KiroJson.decodeFromString<KiroAuth>(execute(Request.Builder().url(url("/auth")).get().build()))
    }

    /** Saves the API key (and where Kiro runs) on the bridge; the running Kiro is restarted with it. */
    suspend fun saveApiKey(apiKey: String, container: String = "", bin: String = ""): Result<Unit> = runCatching {
        val body = buildJsonObject {
            put("api_key", apiKey)
            if (container.isNotBlank()) put("container", container)
            if (bin.isNotBlank()) put("bin", bin)
        }
        val r = KiroJson.decodeFromString<KiroSimpleResponse>(execute(post("/auth/key", body)))
        if (!r.success) error(r.error ?: "The server did not save the API key")
    }

    suspend fun clearApiKey(): Result<Unit> = runCatching {
        val r = KiroJson.decodeFromString<KiroSimpleResponse>(execute(post("/auth/clear", JsonObject(emptyMap()))))
        if (!r.success) error(r.error ?: "The server did not clear the API key")
    }

    /** Saves a file on the server (the bridge's `/api/upload`); its path there. */
    suspend fun upload(fileName: String, base64: String, projectPath: String): Result<String> = runCatching {
        val body = buildJsonObject {
            put("filename", JsonPrimitive(fileName))
            put("base64Data", JsonPrimitive(base64))
            if (projectPath.isNotBlank()) put("projectPath", JsonPrimitive(projectPath))
        }
        val req = Request.Builder().url(AuthPreferences.currentBridgeHttpUrl.trimEnd('/') + "/api/upload")
            .post(KiroJson.encodeToString(JsonElement.serializer(), body).toRequestBody(jsonType)).build()
        KiroJson.parseToJsonElement(execute(req)).obj().str("path") ?: error("the server did not save the file")
    }
}
