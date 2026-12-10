package ai.antigem.data.agent.kiro

import android.app.Application
import android.util.Log
import ai.antigem.data.agent.AgentChatBackend
import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.data.agent.claude.isBridgeUnreachable
import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.long
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ModelFamily
import ai.antigem.domain.model.TokenUsage
import ai.antigem.domain.model.ToolCall
import ai.antigem.i18n.L
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Whether Kiro can be used, as the chat screen and the settings show it. */
enum class KiroState(private val labelText: () -> String) {
    CHECKING({ L.agent.kiroChatBackend.checking }),
    READY({ L.agent.kiroChatBackend.ready }),
    NOT_INSTALLED({ L.agent.kiroChatBackend.notInstalled }),
    DISABLED({ L.agent.kiroChatBackend.turnedOffOnTheServer }),
    OUTDATED({ L.agent.kiroChatBackend.serverUpdateNeeded }),
    OFFLINE({ L.agent.kiroChatBackend.serverOffline }),
    ERROR({ L.agent.kiroChatBackend.error });

    val label: String get() = labelText()

    /** Sending a message cannot work in this state. */
    val isBlocking get() = this == NOT_INSTALLED || this == DISABLED || this == OUTDATED || this == OFFLINE
}

/**
 * Kiro chat backend. The bridge runs one `kiro-cli acp` (the Agent Client Protocol, JSON-RPC over stdio) for every
 * Kiro chat: this class creates / loads a session per chat, sends prompts, follows the streamed `session/update`
 * notifications, and answers the tool permission requests Kiro waits on. Kiro cannot list its sessions, so the chats
 * and their messages are kept on the phone ([KiroChatStore]); [KiroProtocol] reads the ACP messages.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class KiroChatBackend(
    private val application: Application,
    private val backendScope: CoroutineScope,
    private val store: ChatSessionStore,
    val prefs: KiroPreferences,
    val client: KiroBridgeClient = KiroBridgeClient(),
    /** Model picked in this backend becomes the default for new chats (false for Jarvis' own chats). */
    private val rememberChoices: Boolean = true
) : AgentChatBackend {

    override val kind = AgentKind.KIRO

    private val _conversations = MutableStateFlow<List<Conversation>>(emptyList())
    override val conversations: StateFlow<List<Conversation>> = _conversations.asStateFlow()
    override val currentConversation: StateFlow<Conversation?> = store.currentConversation.asStateFlow()
    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    override val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()
    private val _conversationError = MutableStateFlow<String?>(null)
    override val conversationError: StateFlow<String?> = _conversationError.asStateFlow()
    private val _isStreaming = MutableStateFlow(false)
    override val isStreaming: StateFlow<Boolean> = _isStreaming.asStateFlow()
    private val _isLoadingConversation = MutableStateFlow(false)
    override val isLoadingConversation: StateFlow<Boolean> = _isLoadingConversation.asStateFlow()

    /** A turn of the chat on screen is running (also while it waits for an approval). */
    val isCurrentChatActivelyRunning: StateFlow<Boolean> = _isStreaming.asStateFlow()

    private val _state = MutableStateFlow(KiroState.CHECKING)
    val state: StateFlow<KiroState> = _state.asStateFlow()
    private val _status = MutableStateFlow<KiroStatus?>(null)
    /** The bridge's last status answer (version, binary, error). */
    val status: StateFlow<KiroStatus?> = _status.asStateFlow()

    private val _availableModels = MutableStateFlow<List<AiModel>>(emptyList())
    val availableModels: StateFlow<List<AiModel>> = _availableModels.asStateFlow()
    private val _modelsError = MutableStateFlow<String?>(null)
    val modelsError: StateFlow<String?> = _modelsError.asStateFlow()
    private val _isRefreshingModels = MutableStateFlow(false)
    val isRefreshingModels: StateFlow<Boolean> = _isRefreshingModels.asStateFlow()
    private val _selectedModelId = MutableStateFlow(prefs.model.value)
    val selectedModelId: StateFlow<String> = _selectedModelId.asStateFlow()

    private val _pendingApprovals = MutableStateFlow<List<KiroPending>>(emptyList())
    /** Permission requests Kiro waits on (answered through the bridge by [KiroPending.key]). */
    val pendingApprovals: StateFlow<List<KiroPending>> = _pendingApprovals.asStateFlow()

    private val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice.asStateFlow()

    private val _cliJob = MutableStateFlow<KiroCliJob?>(null)
    /** The last install / update / login of Kiro started from the app. */
    val cliJob: StateFlow<KiroCliJob?> = _cliJob.asStateFlow()

    private val _slashCommands = MutableStateFlow(BUILTIN_COMMANDS)
    /** Kiro's commands for the "/" menu of a Kiro chat. */
    val slashCommands: StateFlow<List<ai.antigem.data.remote.SlashCommandItem>> = _slashCommands.asStateFlow()

    private val _toasts = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val toasts: SharedFlow<String> = _toasts

    /** Called after each finished turn of the chat on screen. */
    var onTurnFinished: () -> Unit = {}

    // ---- touched only on [worker]
    private val worker = Dispatchers.Default.limitedParallelism(1)
    private val chats = KiroChatStore(application)
    private val chatMap = LinkedHashMap<String, KiroChat>()
    /** The chat the user started but has not sent anything in yet (not saved). */
    private var draft: KiroChat? = null
    /** The chat on screen. */
    @Volatile private var openId: String? = null
    /** Turns being written: conversation id → live text / thought / tools (also for chats left while running). */
    private val live = ConcurrentHashMap<String, LiveTurn>()
    private val sessionToChat = HashMap<String, String>()
    private val loadedSessions = HashSet<String>()
    /** session id → bridge event seq the history replay ended at (session/load); older updates are the replay. */
    private val loadBarrier = HashMap<String, Long>()
    private var pendingMap = LinkedHashMap<String, KiroPending>()
    private var lastSeq = -1L
    private var loopJob: Job? = null
    private var eventsJob: Job? = null

    private class LiveTurn(
        val conversationId: String,
        var sessionId: String,
        var assistant: ChatMessage,
        val text: StringBuilder = StringBuilder(),
        val thought: StringBuilder = StringBuilder(),
        val tools: LinkedHashMap<String, ToolCall> = LinkedHashMap()
    )

    // ------------------------------------------------------------------ lifecycle

    /** Kiro is enabled: load the chats, check the server and follow the ACP event stream. */
    fun start() {
        if (loopJob?.isActive == true) return
        backendScope.launch(worker) { loadChats() }
        loopJob = backendScope.launch {
            refreshStatus()
            while (isActive) {
                delay(if (_state.value == KiroState.READY) 60_000 else 15_000)
                if (_state.value != KiroState.READY) refreshStatus()
            }
        }
        eventsJob = backendScope.launch(worker) {
            var backoff = 1_000L
            while (isActive) {
                var off = false
                client.events(if (lastSeq >= 0) lastSeq + 1 else -1).collect { ev ->
                    when (ev) {
                        is KiroSocketEvent.Opened -> backoff = 1_000L
                        is KiroSocketEvent.Frame -> handleFrame(ev.frame)
                        is KiroSocketEvent.Closed -> {
                            if (ev.disabled) { _state.value = KiroState.DISABLED; off = true }
                            if (ev.outdated) { _state.value = KiroState.OUTDATED; off = true }
                            if (!off && _state.value == KiroState.READY) {
                                backendScope.launch(worker) { if (_state.value == KiroState.READY) refreshStatus() }
                            }
                        }
                    }
                }
                delay(if (off) 60_000 else backoff)
                backoff = (backoff * 2).coerceAtMost(15_000L)
            }
        }
    }

    /** Kiro was turned off: stop everything and forget its chats. */
    fun stop() {
        loopJob?.cancel(); loopJob = null
        eventsJob?.cancel(); eventsJob = null
        detach()
        backendScope.launch(worker) {
            chatMap.clear()
            draft = null
            live.clear()
            sessionToChat.clear()
            loadedSessions.clear()
            loadBarrier.clear()
            pendingMap.clear()
            _conversations.value = emptyList()
        }
    }

    /** Leaves the chat on screen (another agent's chat opens). */
    fun detach() {
        openId = null
        _isStreaming.value = false
        _isLoadingConversation.value = false
        _pendingApprovals.value = emptyList()
        _notice.value = null
        _messages.value = emptyList()
    }

    override fun retryConnections() {
        backendScope.launch(worker) { loadChats() }
        backendScope.launch {
            refreshStatus(showProgress = true)
            refreshModels()
        }
    }

    override fun onAppForegrounded() {
        backendScope.launch {
            if (_state.value != KiroState.READY) refreshStatus()
        }
    }

    private fun loadChats() {
        chats.list().forEach { chatMap[it.id] = it }
        publishConversations()
    }

    /**
     * Asks the bridge whether Kiro is there. An unreachable bridge right after the app starts keeps "Checking…" and is
     * asked again every 2 s (the local server is still coming up).
     */
    suspend fun refreshStatus(showProgress: Boolean = false) {
        if (showProgress && _state.value != KiroState.READY) _state.value = KiroState.CHECKING
        var result = client.status()
        while (result.exceptionOrNull()?.isBridgeUnreachable() == true &&
            ai.antigem.data.agent.claude.BridgeStartup.isStartingUp()
        ) {
            if (_state.value != KiroState.READY) _state.value = KiroState.CHECKING
            delay(2_000)
            result = client.status()
        }
        result.onSuccess { st ->
            ai.antigem.data.agent.claude.BridgeStartup.markReached()
            _status.value = st
            _state.value = if (st.installed) KiroState.READY else KiroState.NOT_INSTALLED
        }.onFailure { e ->
            _state.value = when {
                e is KiroUnavailableException && e.disabled -> KiroState.DISABLED
                e is KiroUnavailableException && e.outdated -> KiroState.OUTDATED
                e is java.io.IOException -> KiroState.OFFLINE
                else -> KiroState.ERROR
            }
            _status.value = KiroStatus(error = e.message)
        }
    }

    /** Installs ("install") or updates ("update") Kiro on the server and follows the job's log. */
    fun startCliJob(action: String) {
        backendScope.launch {
            client.startCliJob(action)
                .onSuccess { job ->
                    _cliJob.value = job
                    while (isActive) {
                        delay(1_500)
                        val j = client.cliJob().getOrNull() ?: continue
                        _cliJob.value = j
                        if (!j.running) {
                            val ok = j.exit_code == 0
                            _toasts.tryEmit(
                                if (ok) "Kiro ${if (action == "login") "signed in" else if (action == "install") "installed" else "is up to date"}"
                                else "Kiro $action failed"
                            )
                            refreshStatus()
                            if (ok) refreshModels()
                            break
                        }
                    }
                }
                .onFailure { _toasts.tryEmit("Could not start the $action: ${it.message}") }
        }
    }

    /** Picks up a job that is still running (the settings page was reopened). */
    fun refreshCliJob() {
        backendScope.launch { client.cliJob().getOrNull()?.let { _cliJob.value = it } }
    }

    fun restartServer(onDone: (String?) -> Unit = {}) {
        backendScope.launch {
            val r = client.restart()
            refreshStatus()
            onDone(r.exceptionOrNull()?.message)
        }
    }

    fun refreshModels() {
        backendScope.launch {
            if (_isRefreshingModels.value) return@launch
            _isRefreshingModels.value = true
            _modelsError.value = null
            client.models()
                .onSuccess { applySessionInfo(it) }
                .onFailure { e -> _modelsError.value = e.message ?: "Kiro did not list its models" }
            _isRefreshingModels.value = false
        }
    }

    /** Kiro lists its models in a session; the "/" skills do not exist here. */
    fun refreshSkills(force: Boolean = true) {
        _slashCommands.value = BUILTIN_COMMANDS
    }

    // ------------------------------------------------------------------ chats

    private fun currentChat(): KiroChat? {
        val id = openId ?: return null
        return chatMap[id] ?: draft?.takeIf { it.id == id }
    }

    private fun publishConversations() {
        val all = LinkedHashMap<String, KiroChat>()
        chatMap.forEach { (id, c) -> all[id] = c }
        draft?.let { all[it.id] = it }
        _conversations.value = all.values.map { it.toConversation() }.sortedByDescending { it.updatedAt }
    }

    private fun KiroChat.toConversation() = Conversation(
        id = id,
        title = title,
        modelId = modelId,
        sessionId = sessionId.ifBlank { id },
        createdAt = createdAt,
        updatedAt = updatedAt,
        agent = AgentKind.KIRO,
        archived = archived,
        isRunning = live.containsKey(id)
    )

    private fun saveChat(chat: KiroChat) {
        chatMap[chat.id] = chat
        if (draft?.id == chat.id) draft = null
        chats.save(chat)
        publishConversations()
    }

    override fun startNewChat() {
        val id = NEW_PREFIX + UUID.randomUUID()
        val model = _selectedModelId.value.takeIf { it.isNotBlank() } ?: prefs.model.value
        openId = id
        _messages.value = emptyList()
        _isStreaming.value = false
        _isLoadingConversation.value = false
        _conversationError.value = null
        _notice.value = null
        _pendingApprovals.value = emptyList()
        store.currentConversation.value = Conversation(id = id, title = "New Chat", modelId = model, sessionId = id, agent = AgentKind.KIRO)
        backendScope.launch(worker) {
            draft = KiroChat(id = id, title = "New Chat", modelId = model)
            publishConversations()
        }
    }

    override fun selectConversation(id: String) {
        openId = id
        _messages.value = emptyList()
        _isLoadingConversation.value = true
        _conversationError.value = null
        _notice.value = null
        _pendingApprovals.value = emptyList()
        _conversations.value.find { it.id == id }?.let { conv ->
            store.currentConversation.value = conv
            if (conv.modelId.isNotBlank()) _selectedModelId.value = conv.modelId
        }
        backendScope.launch(worker) {
            val chat = draft?.takeIf { it.id == id } ?: chatMap[id] ?: chats.load(id)?.also { chatMap[id] = it }
            if (openId != id) return@launch
            if (chat == null) {
                draft = KiroChat(id = id, title = "New Chat", modelId = _selectedModelId.value)
                store.currentConversation.value = Conversation(id = id, title = "New Chat", modelId = _selectedModelId.value, sessionId = id, agent = AgentKind.KIRO)
                _messages.value = emptyList()
                _isLoadingConversation.value = false
                publishConversations()
                return@launch
            }
            if (chat.modelId.isNotBlank()) _selectedModelId.value = chat.modelId
            store.currentConversation.value = chat.toConversation()
            _messages.value = visibleMessages(chat)
            _isLoadingConversation.value = false
            syncPending()
            publishConversations()
        }
    }

    private fun visibleMessages(chat: KiroChat): List<ChatMessage> {
        val l = live[chat.id] ?: return chat.messages
        return chat.messages + l.assistant
    }

    override fun deleteConversation(id: String) {
        backendScope.launch(worker) {
            chatMap.remove(id)
            if (draft?.id == id) draft = null
            chats.delete(id)
            live.remove(id)
            sessionToChat.entries.removeAll { it.value == id }
            pendingMap.entries.removeAll { it.value.sessionId != null && sessionToChat[it.value.sessionId] == id }
            syncPending()
            publishConversations()
        }
        if (openId == id) startNewChat()
    }

    override fun forkConversation(id: String) {
        backendScope.launch(worker) {
            val src = chatMap[id] ?: chats.load(id) ?: return@launch
            val copy = src.copy(
                id = CHAT_PREFIX + UUID.randomUUID(),
                title = src.title + " (fork)",
                sessionId = "",
                createdAt = now(),
                updatedAt = now()
            )
            saveChat(copy)
            selectConversation(copy.id)
        }
    }

    fun renameConversation(id: String, title: String) {
        backendScope.launch(worker) {
            val chat = chatMap[id] ?: draft?.takeIf { it.id == id } ?: chats.load(id) ?: return@launch
            val changed = chat.copy(title = title)
            if (draft?.id == id) draft = changed else saveChat(changed)
            if (store.currentConversation.value?.id == id) store.currentConversation.value = changed.toConversation()
            publishConversations()
        }
    }

    fun setArchived(id: String, archived: Boolean) {
        backendScope.launch(worker) {
            val chat = chatMap[id] ?: chats.load(id) ?: return@launch
            saveChat(chat.copy(archived = archived))
        }
    }

    /** Messages of a chat that is not open (export / share from the sidebar). */
    suspend fun loadMessages(id: String): List<ChatMessage> = chats.load(id)?.messages.orEmpty()

    // ------------------------------------------------------------------ sending

    private fun workspaceOf(conv: Conversation): String =
        conv.workspaceUri.removePrefix("file://").takeIf { it.startsWith("/") }
            ?: ai.antigem.data.daemon.IdeDaemonManager.activeProject.value?.path?.removePrefix("file://")?.takeIf { it.startsWith("/") }
            ?: ""

    override fun sendMessage(content: String) {
        val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.KIRO } ?: return
        val atts = store.attachments.value
        val text = content.trim()
        if (text.isEmpty() && atts.isEmpty()) return
        if (_state.value.isBlocking) {
            _toasts.tryEmit("Kiro is not available: ${_state.value.label}. Check Settings → Kiro.")
            return
        }
        store.attachments.value = emptyList()
        backendScope.launch(worker) {
            val base = chatMap[conv.id] ?: draft?.takeIf { it.id == conv.id }
                ?: KiroChat(id = conv.id, title = "New Chat", modelId = _selectedModelId.value, workspace = workspaceOf(conv))
            if (live.containsKey(base.id)) {
                _toasts.tryEmit("Kiro is still answering in this chat.")
                return@launch
            }
            val title = if (base.title == "New Chat" || base.title.isBlank()) {
                val first = ai.antigem.data.remote.PromptExpansion.collapse(text.ifBlank { "Attachment" }).lines().firstOrNull { it.isNotBlank() } ?: "Kiro chat"
                first.take(40) + if (first.length > 40) "..." else ""
            } else base.title
            val user = ChatMessage(
                id = UUID.randomUUID().toString(),
                conversationId = base.id,
                role = MessageRole.USER,
                content = text,
                attachments = atts,
                createdAt = now()
            )
            var chat = base.copy(
                title = title,
                modelId = _selectedModelId.value.ifBlank { base.modelId },
                workspace = workspaceOf(conv).ifBlank { base.workspace },
                messages = base.messages + user,
                updatedAt = now()
            )
            val assistantId = UUID.randomUUID().toString()
            val turn = LiveTurn(
                conversationId = chat.id,
                sessionId = chat.sessionId,
                assistant = ChatMessage(
                    id = assistantId,
                    conversationId = chat.id,
                    role = MessageRole.ASSISTANT,
                    content = "",
                    isStreaming = true,
                    modelId = chat.modelId.ifBlank { null },
                    createdAt = now()
                )
            )
            saveChat(chat)
            live[chat.id] = turn
            if (openId == chat.id) {
                store.currentConversation.value = chat.toConversation()
                _isStreaming.value = true
                emit()
            }
            publishConversations()
            _conversationError.value = null
            try {
                val sid = ensureSession(chat)
                if (sid == null) {
                    failTurn(chat.id, "Kiro did not start a session. Check Settings → Kiro.")
                    return@launch
                }
                if (chat.sessionId != sid) {
                    chat = chat.copy(sessionId = sid)
                    sessionToChat[sid] = chat.id
                    saveChat(chat)
                    turn.sessionId = sid
                }
                sessionToChat[sid] = chat.id
                syncPending()
                val r = client.rpc(
                    "session/prompt",
                    buildJsonObject {
                        put("sessionId", sid)
                        put("prompt", promptBlocks(chat.id, text, atts))
                    },
                    timeoutMs = 10 * 60_000L
                )
                if (r.isFailure) failTurn(chat.id, r.exceptionOrNull()?.message ?: "Kiro did not take the message")
                else finishTurn(chat.id, r.getOrNull()?.result?.obj()?.str("stopReason"))
            } catch (e: CancellationException) {
                // Stop: the partial answer that was written stays
                finishTurn(chat.id, "cancelled")
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "prompt failed", e)
                failTurn(chat.id, e.message ?: "Kiro failed")
            }
        }
    }

    private fun promptBlocks(chatId: String, text: String, atts: List<ChatAttachment>): JsonArray = buildJsonArray {
        add(buildJsonObject {
            put("type", "text")
            put("text", text.ifBlank { "See the attached file." })
        })
        atts.forEach { a ->
            val b64 = a.base64?.substringAfter("base64,")?.takeIf { it.isNotBlank() }
            when {
                b64 != null -> add(buildJsonObject {
                    put("type", "image")
                    put("data", b64)
                    put("mimeType", a.mimeType ?: "image/jpeg")
                })
                a.path.startsWith("/") -> add(buildJsonObject {
                    put("type", "resource_link")
                    put("uri", "file://" + a.path)
                    put("name", a.name)
                    a.mimeType?.let { put("mimeType", it) }
                })
            }
        }
    }

    /** The chat's ACP session: a new one, or the old one loaded into the current `kiro-cli acp` process. */
    private suspend fun ensureSession(chat: KiroChat): String? {
        val cwd = chat.workspace.takeIf { it.isNotBlank() } ?: "/"
        if (chat.sessionId.isNotBlank()) {
            if (chat.sessionId in loadedSessions) return chat.sessionId
            val r = client.rpc(
                "session/load",
                buildJsonObject {
                    put("sessionId", chat.sessionId)
                    put("cwd", cwd)
                    put("mcpServers", JsonArray(emptyList()))
                },
                timeoutMs = 120_000
            )
            val call = r.getOrNull()
            if (call != null) {
                call.seq?.let { loadBarrier[chat.sessionId] = it }
                loadedSessions.add(chat.sessionId)
                val current = applySessionInfo(call.result)
                _selectedModelId.value.takeIf { it.isNotBlank() && it != current }
                    ?.let { model -> setModelOnSession(chat.sessionId, model) }
                return chat.sessionId
            }
            Log.w(TAG, "session/load failed, starting a new session: ${r.exceptionOrNull()?.message}")
        }
        val r = client.rpc(
            "session/new",
            buildJsonObject {
                put("cwd", cwd)
                put("mcpServers", JsonArray(emptyList()))
                _selectedModelId.value.takeIf { it.isNotBlank() }?.let { model ->
                    put("_meta", buildJsonObject { put("kiro", buildJsonObject { put("modelId", model) }) })
                }
            },
            timeoutMs = 120_000
        )
        val call = r.getOrNull() ?: return null
        val value = call.result.obj()
        val sid = value.str("sessionId") ?: return null
        loadedSessions.add(sid)
        val current = applySessionInfo(call.result)
        _selectedModelId.value.takeIf { it.isNotBlank() && it != current }?.let { model -> setModelOnSession(sid, model) }
        return sid
    }

    /**
     * Changes the model of a loaded session. Kiro CLI 3.x advertises it as the "model" config option
     * (`session/set_config_option`); older builds take `session/set_model`.
     */
    private suspend fun setModelOnSession(sessionId: String, modelId: String) {
        val base = buildJsonObject { put("sessionId", sessionId); put("configId", "model"); put("value", modelId) }
        if (client.rpc("session/set_config_option", base).isSuccess) return
        if (client.rpc("session/set_config_option", buildJsonObject {
                put("sessionId", sessionId); put("configId", "model"); put("type", "id"); put("value", modelId)
            }).isSuccess) return
        client.rpc("session/set_model", buildJsonObject { put("sessionId", sessionId); put("modelId", modelId) })
    }

    /**
     * Reads the models a `session/new` / `session/load` answer (or a `config_option_update`) carries. Kiro CLI 3.x
     * lists them as a `configOptions` entry (`category` / `configId` "model"); older builds send `models`.
     */
    private fun applySessionInfo(result: JsonElement): String? {
        val o = result.obj() ?: return null
        val models = o.o("models")
        var list = models?.a("availableModels").orEmpty().mapNotNull { modelEntry(it) }
        var current = models?.str("currentModelId")
        if (list.isEmpty()) {
            val modelOption = o.a("configOptions").orEmpty().mapNotNull { it.obj() }.firstOrNull {
                it.str("category") == "model" || it.str("configId") == "model" || it.str("id") == "model"
            }
            if (modelOption != null) {
                if (current.isNullOrBlank()) current = modelOption.str("currentValue")
                list = modelOption.a("options").orEmpty().flatMap { option ->
                    val grouped = option.obj()?.a("options")
                    if (grouped != null) grouped.mapNotNull { modelEntry(it) }
                    else listOfNotNull(modelEntry(option))
                }
            }
        }
        if (list.isNotEmpty()) {
            _availableModels.value = list
            _modelsError.value = null
        }
        current?.takeIf { it.isNotBlank() }?.let { cur ->
            val picked = _selectedModelId.value
            if (picked.isBlank() || list.none { it.id == picked }) _selectedModelId.value = cur
        }
        return current?.takeIf { it.isNotBlank() }
    }

    /** One model of an ACP answer: `value`/`name` in a V3 config option, `modelId`/`name` in the older `models`. */
    private fun modelEntry(item: JsonElement): AiModel? {
        val m = item.obj() ?: return null
        val id = m.str("value") ?: m.str("modelId") ?: m.str("id") ?: return null
        return AiModel(
            id = id,
            displayName = m.str("name")?.ifBlank { null } ?: id,
            family = if (id.contains("claude", ignoreCase = true)) ModelFamily.CLAUDE else ModelFamily.OTHER,
            description = m.str("description").orEmpty()
        )
    }

    private fun applyUpdate(sessionId: String, update: JsonObject) {
        // Kiro pushes the complete option list just after a session starts, before the first turn: keep the model list
        // even when no reply is streaming.
        if (update.str("sessionUpdate") == "config_option_update") {
            applySessionInfo(update)
            return
        }
        val conversationId = sessionToChat[sessionId]
            ?: live.entries.firstOrNull { it.value.sessionId == sessionId }?.key
            ?: return
        val turn = live[conversationId] ?: return
        when (update.str("sessionUpdate")) {
            "agent_message_chunk" -> {
                turn.text.append(KiroProtocol.contentText(update["content"]))
                refreshLive(conversationId)
            }
            "agent_thought_chunk" -> {
                turn.thought.append(KiroProtocol.contentText(update["content"]))
                refreshLive(conversationId)
            }
            "tool_call", "tool_call_update" -> {
                val id = update.str("toolCallId")
                val tool = KiroProtocol.toolCall(update, id?.let { turn.tools[it] })
                if (tool != null) {
                    turn.tools[tool.id] = tool
                    refreshLive(conversationId)
                }
            }
            "plan" -> {
                val lines = update.a("entries").orEmpty().mapNotNull { e ->
                    val o = e.obj() ?: return@mapNotNull null
                    o.str("content")?.let { c -> (o.str("status")?.let { "[$it] " } ?: "") + c }
                }
                if (lines.isNotEmpty()) {
                    turn.text.append(lines.joinToString("\n", prefix = if (turn.text.isEmpty()) "" else "\n\n"))
                    refreshLive(conversationId)
                }
            }
            "available_commands_update" -> {
                val commands = update.a("availableCommands").orEmpty().mapNotNull { c ->
                    val o = c.obj() ?: return@mapNotNull null
                    val name = o.str("name") ?: return@mapNotNull null
                    ai.antigem.data.remote.SlashCommandItem(
                        name = name, command = "/$name", description = o.str("description").orEmpty(), type = "command"
                    )
                }
                if (commands.isNotEmpty()) _slashCommands.value = BUILTIN_COMMANDS + commands
            }
        }
    }

    private fun refreshLive(conversationId: String) {
        val turn = live[conversationId] ?: return
        turn.assistant = turn.assistant.copy(
            content = turn.text.toString(),
            thoughtText = turn.thought.toString().ifEmpty { null },
            toolCalls = turn.tools.values.toList(),
            isStreaming = true
        )
        if (openId == conversationId) emit()
    }

    private fun finishTurn(conversationId: String, stopReason: String?) {
        val turn = live.remove(conversationId) ?: return
        val chat = chatMap[conversationId] ?: return
        val answer = turn.assistant.copy(
            content = turn.text.toString(),
            thoughtText = turn.thought.toString().ifEmpty { null },
            toolCalls = turn.tools.values.toList(),
            isStreaming = false,
            tokenUsage = stopReason?.let { TokenUsage(stopReason = it) }
        )
        val changed = chat.copy(messages = chat.messages + answer, updatedAt = now())
        saveChat(changed)
        if (openId == conversationId) {
            _isStreaming.value = false
            emit()
            onTurnFinished()
        }
        syncPending()
        publishConversations()
    }

    private fun failTurn(conversationId: String, message: String) {
        val turn = live.remove(conversationId)
        val chat = chatMap[conversationId] ?: return
        val partial = turn?.text?.toString().orEmpty()
        val answer = ChatMessage(
            id = turn?.assistant?.id ?: UUID.randomUUID().toString(),
            conversationId = conversationId,
            role = MessageRole.ASSISTANT,
            content = partial.trim(),
            isStreaming = false,
            modelId = _selectedModelId.value.ifBlank { null },
            createdAt = now()
        )
        saveChat(chat.copy(messages = chat.messages + answer, updatedAt = now()))
        if (openId == conversationId) {
            _conversationError.value = message
            _isStreaming.value = false
            emit()
        }
        syncPending()
        publishConversations()
    }

    private fun emit() {
        val id = openId ?: return
        val chat = chatMap[id] ?: draft?.takeIf { it.id == id } ?: return
        _messages.value = visibleMessages(chat)
    }

    override fun stopStreaming() {
        val id = openId ?: return
        backendScope.launch(worker) {
            interrupt(id).onFailure { _toasts.tryEmit("Could not stop: ${it.message}") }
        }
    }

    /** Stops the turn of [conversationId] (the ACP `session/cancel`, a notification: its session id is enough). */
    suspend fun interrupt(conversationId: String): Result<Unit> = runCatching {
        val chat = chatMap[conversationId] ?: draft?.takeIf { it.id == conversationId } ?: chats.load(conversationId)
            ?: return@runCatching
        val sid = live[conversationId]?.sessionId ?: chat.sessionId
        if (sid.isNotBlank()) client.notify("session/cancel", buildJsonObject { put("sessionId", sid) }).getOrThrow()
    }

    // ------------------------------------------------------------------ edit / retry

    /** Writes the answer of the last user message again. */
    fun regenerate(messageId: String) {
        backendScope.launch(worker) {
            val chat = currentChat() ?: return@launch
            val i = chat.messages.indexOfFirst { it.id == messageId }
            if (i < 0) return@launch
            val userIndex = if (chat.messages[i].role == MessageRole.USER) i
                else chat.messages.subList(0, i).indexOfLast { it.role == MessageRole.USER }
            if (userIndex < 0) return@launch
            val text = chat.messages[userIndex].content
            val kept = chat.copy(messages = chat.messages.take(userIndex), updatedAt = now())
            saveChat(kept)
            if (openId == kept.id) emit()
            sendMessage(text)
        }
    }

    /** Takes back a sent message and what came after it; its text goes back to the input box. */
    fun editMessage(messageId: String, onRestored: (String) -> Unit) {
        backendScope.launch(worker) {
            val chat = currentChat() ?: return@launch
            val i = chat.messages.indexOfFirst { it.id == messageId && it.role == MessageRole.USER }
            if (i < 0) return@launch
            val text = chat.messages[i].content
            saveChat(chat.copy(messages = chat.messages.take(i), updatedAt = now()))
            if (openId == chat.id) emit()
            onRestored(text)
        }
    }

    // ------------------------------------------------------------------ models

    fun selectModel(modelId: String) {
        _selectedModelId.value = modelId
        if (rememberChoices) prefs.setModel(modelId)
        val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.KIRO } ?: return
        store.currentConversation.value = conv.copy(modelId = modelId)
        val chat = currentChat() ?: return
        backendScope.launch(worker) {
            saveChat(chat.copy(modelId = modelId))
            val sid = chat.sessionId
            if (sid.isNotBlank() && sid in loadedSessions) setModelOnSession(sid, modelId)
        }
    }

    /** What a "/" command opens in the app instead of being sent (the chat screen handles it). */
    enum class AppCommand { MODEL_PICKER, SETTINGS, NEW_CHAT }

    fun appCommand(text: String): AppCommand? = when (text.trim().lowercase()) {
        "/model", "/models" -> AppCommand.MODEL_PICKER
        "/status", "/account", "/login", "/logout" -> AppCommand.SETTINGS
        "/new", "/clear" -> AppCommand.NEW_CHAT
        else -> null
    }

    // ------------------------------------------------------------------ approvals

    /** Answers a permission request, allowing it (once, or for the rest of the session with [always]). */
    fun approve(key: String, always: Boolean = false) {
        val p = pendingMap[key] ?: return
        val option = p.options.firstOrNull { it.isAllow && (if (always) it.isAlways else !it.isAlways) }
            ?: p.options.firstOrNull { it.isAllow }
        if (option == null) {
            deny(key, null)
            return
        }
        reply(key, buildJsonObject {
            put("outcome", buildJsonObject {
                put("outcome", "selected")
                put("optionId", option.optionId)
            })
        })
    }

    /** Declines a permission request (Kiro gets the `rejected` option, or `cancelled` when it offers none). */
    fun deny(key: String, feedback: String?) {
        val p = pendingMap[key] ?: return
        val reject = p.options.firstOrNull { it.isReject && !it.isAlways } ?: p.options.firstOrNull { it.isReject }
        reply(
            key,
            if (reject != null) buildJsonObject {
                put("outcome", buildJsonObject {
                    put("outcome", "selected")
                    put("optionId", reject.optionId)
                })
            } else buildJsonObject {
                put("outcome", buildJsonObject { put("outcome", "cancelled") })
            }
        )
    }

    private fun reply(key: String, result: JsonElement) {
        pendingMap.remove(key)?.let { syncPending() }
        backendScope.launch(worker) { client.reply(key, result) }
    }

    fun approveTool(toolCall: ToolCall) {
        pendingMap.values.firstOrNull { it.toolCallId == toolCall.id }?.let { approve(it.key) }
    }

    fun rejectTool(toolCall: ToolCall, reason: String?) {
        pendingMap.values.firstOrNull { it.toolCallId == toolCall.id }?.let { deny(it.key, reason) }
    }

    fun submitChoices(toolCall: ToolCall, responses: List<ai.antigem.data.remote.dto.AskQuestionResponseItemDto>) = Unit
    fun cancelChoices(toolCall: ToolCall) = Unit

    private fun syncPending() {
        val session = currentChat()?.sessionId.orEmpty()
        _pendingApprovals.value = if (session.isBlank()) emptyList() else pendingMap.values.filter { it.sessionId == session }
    }

    // ------------------------------------------------------------------ events

    private fun handleFrame(frame: JsonObject) {
        when (frame.str("type")) {
            "bridge_state" -> {
                if (frame.str("event") == "exited") {
                    loadedSessions.clear()
                    loadBarrier.clear()
                    val open = openId
                    if (open != null && live.containsKey(open)) failTurn(open, "Kiro stopped")
                }
            }
            "bridge_line" -> {
                val seq = frame.long("seq")
                if (seq != null && seq > lastSeq) lastSeq = seq
                val data = frame.o("data") ?: return
                handleLine(data, frame.str("key"), seq)
            }
        }
    }

    private fun handleLine(data: JsonObject, key: String?, seq: Long?) {
        val method = data.str("method") ?: return
        if (!key.isNullOrBlank() && method == "session/request_permission") {
            KiroProtocol.pending(key, data)?.let {
                pendingMap[key] = it
                syncPending()
            }
            return
        }
        if (method != "session/update") return
        val params = data.o("params") ?: return
        val sessionId = params.str("sessionId") ?: return
        val barrier = loadBarrier[sessionId]
        if (seq != null && barrier != null && seq < barrier) return
        params.o("update")?.let { applyUpdate(sessionId, it) }
    }

    // ------------------------------------------------------------------ auth

    /** Saves the API key (and where Kiro runs) on the bridge; the running Kiro restarts with it. */
    fun saveApiKey(apiKey: String, container: String = "", bin: String = "", onDone: (String?) -> Unit = {}) {
        backendScope.launch {
            val r = client.saveApiKey(apiKey, container, bin)
            if (r.isSuccess) {
                if (container.isNotBlank()) prefs.setContainer(container)
                if (bin.isNotBlank()) prefs.setBin(bin)
                refreshStatus()
                _toasts.tryEmit("Kiro API key saved")
            }
            onDone(r.exceptionOrNull()?.message)
        }
    }

    fun clearApiKey(onDone: (String?) -> Unit = {}) {
        backendScope.launch {
            val r = client.clearApiKey()
            if (r.isSuccess) {
                refreshStatus()
                _toasts.tryEmit("Kiro API key cleared")
            }
            onDone(r.exceptionOrNull()?.message)
        }
    }

    /** Starts the `kiro-cli login` job (its browser link / device code shows in the job log). */
    fun startLogin() = startCliJob("login")

    fun currentJob(): KiroCliJob? = _cliJob.value

    private fun now() = System.currentTimeMillis()

    companion object {
        private const val TAG = "KiroBackend"
        const val NEW_PREFIX = "kiro-new-"
        const val CHAT_PREFIX = "kiro-"

        /** Kiro's commands in the "/" menu of a Kiro chat. */
        val BUILTIN_COMMANDS get() = listOf(
            ai.antigem.data.remote.SlashCommandItem("model", "/model", "Pick the model", "app"),
            ai.antigem.data.remote.SlashCommandItem("status", "/status", "Account and CLI settings", "app"),
            ai.antigem.data.remote.SlashCommandItem("new", "/new", "Start a new Kiro chat", "app")
        )
    }
}
