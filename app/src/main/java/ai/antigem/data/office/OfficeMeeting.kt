package ai.antigem.data.office

import android.content.Context
import android.content.SharedPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.RoleAgent
import ai.antigem.data.remote.PromptExpansion
import ai.antigem.ui.chat.ChatViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * One thing a meeting decided someone should do, on the office task board.
 * status: pending → working (its agent is on it) → done (with the agent's report) / failed.
 */
data class OfficeActionItem(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    /** The role agent it was assigned to (name matched at meeting end), or null when unclear. */
    val assigneeId: String? = null,
    val status: String = "pending",
    /** The agent's short report once done. */
    val result: String = ""
) {
    val done: Boolean get() = status == "done"
}

/** The office task board: action items meetings produced (persisted), worked on by their agents. */
object OfficeTasks {
    private var sp: SharedPreferences? = null
    private val _tasks = MutableStateFlow<List<OfficeActionItem>>(emptyList())
    val tasks: StateFlow<List<OfficeActionItem>> = _tasks.asStateFlow()

    fun init(context: Context) {
        if (sp != null) return
        val p = context.applicationContext.getSharedPreferences("office_tasks", Context.MODE_PRIVATE)
        _tasks.value = runCatching {
            val arr = JSONArray(p.getString("tasks", "[]") ?: "[]")
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                OfficeActionItem(
                    id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                    title = o.optString("title"),
                    assigneeId = o.optString("assignee").takeIf { it.isNotBlank() },
                    status = o.optString("status", if (o.optBoolean("done", false)) "done" else "pending").ifBlank { "pending" },
                    result = o.optString("result")
                )
            }
        }.getOrDefault(emptyList())
        sp = p
    }

    fun add(items: List<OfficeActionItem>) {
        if (items.isEmpty()) return
        save(_tasks.value + items)
    }

    fun setDone(id: String, done: Boolean) = patch(id, status = if (done) "done" else "pending")

    fun patch(id: String, status: String? = null, result: String? = null) =
        save(_tasks.value.map { if (it.id == id) it.copy(status = status ?: it.status, result = result ?: it.result) else it })

    private fun save(list: List<OfficeActionItem>) {
        _tasks.value = list
        val arr = JSONArray()
        list.forEach { t ->
            arr.put(
                JSONObject().put("id", t.id).put("title", t.title).put("assignee", t.assigneeId ?: "")
                    .put("status", t.status).put("result", t.result)
            )
        }
        sp?.edit()?.putString("tasks", arr.toString())?.apply()
    }
}

/**
 * Live office meetings (Hermes3D's meeting-room workflow, inside AntiGem): role agents gather at the table
 * and talk in turns, each in its own role (hidden instructions + the transcript so far).
 *
 * Live, not scripted:
 * - the user can interject at any time ([say]) and can ask one agent directly ([sayTo]) — that agent answers next;
 * - an agent can end its reply with "@Name: ..." to hand something to a colleague, who then speaks next;
 * - [interrupt] stops the current speaker immediately;
 * - when the host closes with minutes (summary, decisions, action items), each assigned action item is
 *   dispatched to its agent, who does the work in its own chat and reports back onto the task board.
 *
 * Each speaking/working turn is a short throwaway chat on that agent's backend (RoleAgentBuilder's pattern),
 * deleted right after its reply is collected. One meeting at a time.
 */
object OfficeMeeting {

    data class Msg(val speakerId: String, val speakerName: String, val text: String, val isUser: Boolean = false)

    data class Session(
        val id: String = UUID.randomUUID().toString(),
        val topic: String,
        val participantIds: List<String>,
        val hostId: String,
        val transcript: List<Msg> = emptyList(),
        val currentSpeakerId: String? = null,
        val round: Int = 0
    )

    sealed interface State {
        data object Idle : State
        data class Running(val session: Session) : State
        data class Done(val session: Session, val summary: String, val decisions: List<String>) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    /** The sentence the current speaker is saying out loud right now (echo guard for the open mic). */
    private val _lastSpoken = MutableStateFlow("")
    val lastSpoken: StateFlow<String> = _lastSpoken.asStateFlow()

    /** What the current speaker is doing right now: "" (silent), "thinking" (model replying) or "speaking" (voice playing). */
    private val _speakerPhase = MutableStateFlow("")
    val speakerPhase: StateFlow<String> = _speakerPhase.asStateFlow()

    /** Agents the user muted in the meeting: they still write in the transcript, just without voice. */
    @Volatile
    private var mutedIds: Set<String> = emptySet()

    fun setMuted(ids: Set<String>) {
        mutedIds = ids
    }

    /** What the user types into a running meeting; drained into the transcript before the next turn. */
    private val pendingUser = mutableListOf<String>()
    /** Direct questions per agent id; that agent speaks next. */
    private val pendingTargeted = mutableMapOf<String, MutableList<String>>()

    private var job: Job? = null

    /** The meeting runs here, not on the screen's scope: closing the office must not kill (or strand) it. */
    private val meetingScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate
    )
    @Volatile
    private var currentVm: ChatViewModel? = null

    val isRunning: Boolean get() = _state.value is State.Running

    /** The host: a participant whose role/name smells like management, else the first participant. */
    fun hostOf(participants: List<RoleAgent>): RoleAgent =
        participants.firstOrNull { p ->
            val s = (p.role + " " + p.name).lowercase()
            listOf("manager", "ceo", "chief", "head", "lead", "planner").any { it in s }
        } ?: participants.first()

    fun start(scope: CoroutineScope, vm: ChatViewModel, topic: String, participants: List<RoleAgent>) {
        job?.cancel()
        synchronized(pendingUser) { pendingUser.clear() }
        synchronized(pendingTargeted) { pendingTargeted.clear() }
        val host = hostOf(participants)
        val session = Session(topic = topic.trim(), participantIds = participants.map { it.id }, hostId = host.id)
        _state.value = State.Running(session)
        job = meetingScope.launch { runMeeting(vm, session, participants, host) }
    }

    /** The user's line in a running meeting (spoken next, before the following agent turn). */
    fun say(text: String) {
        val t = text.trim()
        if (t.isNotBlank()) synchronized(pendingUser) { pendingUser += t }
    }

    /** Ask one agent directly: it jumps the queue and answers next. */
    fun sayTo(agentId: String, text: String) {
        val t = text.trim()
        if (t.isBlank()) return
        synchronized(pendingTargeted) { pendingTargeted.getOrPut(agentId) { mutableListOf() } += t }
    }

    /** Stop the current speaker right now (its partial reply is kept) and move the meeting on. */
    fun interrupt() {
        turnInterrupted = true
        currentVm?.stopStreaming()
        MeetingVoice.stop()
    }

    /** Ends the meeting now (transcript kept in Done without minutes generation). */
    fun endNow() {
        val s = _state.value as? State.Running ?: return
        job?.cancel()
        job = null
        MeetingVoice.stop()
        _speakerPhase.value = ""
        synchronized(pendingTargeted) { pendingTargeted.clear() }
        _state.value = State.Done(s.session, summary = "", decisions = emptyList())
    }

    fun dismiss() {
        if (!isRunning) _state.value = State.Idle
    }

    private fun drainUser(session: Session): Session {
        val lines = synchronized(pendingUser) {
            val copy = pendingUser.toList()
            pendingUser.clear()
            copy
        }
        if (lines.isEmpty()) return session
        return session.copy(transcript = session.transcript + lines.map { Msg("user", "You", it, isUser = true) })
    }

    /** The next direct question waiting (agent id + joined text), if any. */
    private fun pollTargeted(): Pair<String, String>? {
        synchronized(pendingTargeted) {
            val entry = pendingTargeted.entries.firstOrNull { it.value.isNotEmpty() } ?: return null
            val text = entry.value.joinToString("\n")
            entry.value.clear()
            return entry.key to text
        }
    }

    /** Agents an agent handed something to with "@Name", in the order mentioned (at most two). */
    private fun mentionsOf(text: String, speaker: RoleAgent, participants: List<RoleAgent>): List<String> {
        val found = mutableListOf<Pair<Int, String>>()
        for (p in participants) {
            if (p.id == speaker.id) continue
            for (token in listOf(p.name, p.displayName).filter { it.isNotBlank() }.distinct()) {
                val idx = text.indexOf("@$token", ignoreCase = true)
                if (idx >= 0) {
                    found += idx to p.id
                    break
                }
            }
        }
        return found.sortedBy { it.first }.take(2).map { it.second }
    }

    private suspend fun runMeeting(vm: ChatViewModel, session: Session, participants: List<RoleAgent>, host: RoleAgent) {
        currentVm = vm
        var current = session
        try {
            val byId = participants.associateBy { it.id }
            // One persistent chat per participant for the whole meeting: fast turns, and each agent
            // keeps its own thread (its earlier statements stay in its own context).
            _state.value = State.Running(current.copy(currentSpeakerId = host.id))
            _speakerPhase.value = "thinking"
            val chatIdByAgent = createMeetingChats(vm, participants)
            _speakerPhase.value = ""
            val order = listOf(host) + participants.filter { it.id != host.id }
            val queue = ArrayDeque<String>()
            repeat(2) { order.forEach { queue.addLast(it.id) } }
            var turns = 0
            while (queue.isNotEmpty() && turns < 40) {
                current = drainUser(current)
                val targeted = pollTargeted()
                val nextId = targeted?.first ?: queue.removeFirst()
                val speaker = byId[nextId] ?: continue
                _state.value = State.Running(
                    current.copy(currentSpeakerId = speaker.id, round = turns / participants.size.coerceAtLeast(1) + 1)
                )
                val text = turn(vm, speaker, current, targeted?.second, chatIdByAgent)
                turns++
                if (text.isNotBlank()) {
                    current = current.copy(
                        transcript = current.transcript + Msg(speaker.id, speaker.displayName.ifBlank { "Agent" }, text),
                        currentSpeakerId = null
                    )
                    _state.value = State.Running(current)
                    // Handed to a colleague with "@Name"? They speak next.
                    for (mid in mentionsOf(text, speaker, participants).asReversed()) queue.addFirst(mid)
                }
            }
            current = drainUser(current)
            // The host closes: minutes + decisions + action items as JSON.
            _state.value = State.Running(current.copy(currentSpeakerId = host.id))
            val (summary, decisions, items) = minutes(vm, host, current, participants, chatIdByAgent)
            _state.value = State.Running(current.copy(currentSpeakerId = null))
            val actionItems = items.map { (title, assigneeName) ->
                val assignee = participants.firstOrNull {
                    it.displayName.equals(assigneeName, ignoreCase = true) || it.name.equals(assigneeName, ignoreCase = true)
                } ?: participants.firstOrNull { assigneeName.isNotBlank() && it.name.contains(assigneeName, ignoreCase = true) }
                OfficeActionItem(title = title, assigneeId = assignee?.id)
            }
            OfficeTasks.add(actionItems)
            _state.value = State.Done(current, summary, decisions)
            // The work starts: each assigned agent does its action item and reports back to the board.
            dispatchTasks(vm, actionItems, byId, chatIdByAgent)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.value = State.Done(current, summary = "", decisions = emptyList())
        } finally {
            _speakerPhase.value = ""
            currentVm = null
            job = null
        }
    }

    /** The backend kind an agent's meeting chat runs on. */
    private fun kindFor(vm: ChatViewModel, agent: RoleAgent): AgentKind =
        agent.preferredAgent?.takeIf { it in vm.enabledAgents.value }
            ?: vm.enabledAgents.value.firstOrNull { it != AgentKind.LOCAL } ?: AgentKind.AGY

    /** Creates one persistent chat per participant (tagged to them through RoleAgentStore). */
    private suspend fun createMeetingChats(vm: ChatViewModel, participants: List<RoleAgent>): MutableMap<String, String> {
        val chats = mutableMapOf<String, String>()
        for (p in participants) {
            val before = vm.currentConversation.value?.id
            vm.startChatWithRoleAgent(p)
            val id = withTimeoutOrNull(8_000) {
                vm.currentConversation.first { conv -> !conv?.id.isNullOrBlank() && conv.id != before }
            }?.id
            if (!id.isNullOrBlank()) chats[p.id] = id
        }
        return chats
    }

    /** Selects the agent's persistent meeting chat (creating and remembering it when missing). */
    private suspend fun selectMeetingChat(
        vm: ChatViewModel, agent: RoleAgent, chatIdByAgent: MutableMap<String, String>
    ): String? {
        val known = chatIdByAgent[agent.id]
        if (known != null) {
            vm.selectConversation(known, kindFor(vm, agent))
            return known
        }
        val before = vm.currentConversation.value?.id
        vm.startChatWithRoleAgent(agent)
        val id = withTimeoutOrNull(8_000) {
            vm.currentConversation.first { conv -> !conv?.id.isNullOrBlank() && conv.id != before }
        }?.id
        if (!id.isNullOrBlank()) chatIdByAgent[agent.id] = id
        return id
    }

    /** Index just after the last complete sentence in [content] (0 when none is complete yet). */
    private fun spokenUpToIndex(content: String): Int {
        var last = 0
        for (idx in content.indices) {
            val ch = content[idx]
            if ((ch == '.' || ch == '!' || ch == '?') && (idx == content.length - 1 || content[idx + 1].isWhitespace())) {
                last = idx + 1
            }
        }
        return last
    }

    @Volatile
    private var turnInterrupted = false

    /**
     * One speaking turn in the agent's persistent meeting chat. The reply is spoken sentence by sentence
     * AS it streams in (the first sentence is audible within seconds), unless the agent is muted or the
     * user barged in. Returns the full reply text.
     */
    private suspend fun turn(
        vm: ChatViewModel, speaker: RoleAgent, session: Session, directQuestion: String?,
        chatIdByAgent: MutableMap<String, String>
    ): String {
        selectMeetingChat(vm, speaker, chatIdByAgent)
        val guide = (speaker.instructionsBlock() ?: "") + "\n\n[Office meeting: from the app, not written by the user.]\n" +
            "Meeting topic: ${session.topic}\n" +
            (directQuestion?.let { "\nThe user is asking you DIRECTLY: $it\nAnswer that first, briefly, in your role.\n" } ?: "") +
            (if (session.transcript.isEmpty()) {
                "\nYou are the first to speak. Open with your role's view on this topic.\n"
            } else {
                "\nSo far in this meeting:\n" +
                    session.transcript.takeLast(12).joinToString("\n") { "${it.speakerName}: ${it.text.take(400)}" } +
                    "\n\nNow it is your turn. Speak in your role, build on what was said, " +
                    "add what only your role would know, and disagree openly when your role would. " +
                    "Speak like a person talking in a meeting: 1–3 short, natural sentences " +
                    "(contractions are fine), no lists, headings or code.\n"
            }) +
            "\nParticipants: ${session.participantIds.joinToString(", ") { id ->
                RoleAgentStore.byId(id)?.displayName?.ifBlank { RoleAgentStore.byId(id)?.name.orEmpty() } ?: id
            }}. " +
            "If you want a specific participant to answer or do something, end your reply with \"@Name: what you need from them\" — they will speak next."
        // Let the selected chat finish loading, then remember its existing replies: only a reply
        // created after this send counts as this turn's answer (persistent chats keep old ones).
        withTimeoutOrNull(5_000) { vm.isLoadingConversation.first { !it } }
        val baselineIds = vm.messages.value
            .filter { it.role == MessageRole.ASSISTANT }.map { it.id }.toSet()
        turnInterrupted = false
        _speakerPhase.value = "thinking"
        vm.sendMessage(PromptExpansion.hidden(guide))
        val muted = speaker.id in mutedIds
        var spokenUpTo = 0
        var lastContent = ""
        var idlePolls = 0
        var started = false
        var elapsedMs = 0L
        while (elapsedMs < 300_000) {
            val content = vm.messages.value.lastOrNull {
                it.role == MessageRole.ASSISTANT && it.id !in baselineIds
            }?.content ?: lastContent
            if (content != lastContent) {
                lastContent = content
                idlePolls = 0
            } else {
                idlePolls++
            }
            if (vm.isStreaming.value) started = true
            if (!turnInterrupted && !muted) {
                val upTo = spokenUpToIndex(content)
                if (upTo > spokenUpTo) {
                    val chunk = content.substring(spokenUpTo, upTo).trim()
                    spokenUpTo = upTo
                    if (chunk.isNotBlank()) {
                        _speakerPhase.value = "speaking"
                        _lastSpoken.value = chunk
                        MeetingVoice.speak(chunk, speaker.voiceName)
                        _speakerPhase.value = if (vm.isStreaming.value) "thinking" else ""
                    }
                }
            }
            if (turnInterrupted) break
            if (started && !vm.isStreaming.value && idlePolls >= 4) break
            if (!started && elapsedMs > 90_000) break
            delay(250)
            elapsedMs += 250
        }
        // The tail that never completed a sentence: speak it too (unless barged in / muted).
        if (!turnInterrupted && !muted) {
            val tail = lastContent.substring(spokenUpTo).trim()
            if (tail.isNotBlank()) {
                _speakerPhase.value = "speaking"
                _lastSpoken.value = tail
                MeetingVoice.speak(tail, speaker.voiceName)
            }
        }
        _speakerPhase.value = ""
        return lastContent.trim()
    }

    /** Assigned agents do their meeting action items, one by one, reporting back to the task board. */
    private suspend fun dispatchTasks(vm: ChatViewModel, items: List<OfficeActionItem>, byId: Map<String, RoleAgent>, chatIdByAgent: MutableMap<String, String>) {
        for (item in items) {
            val agentId = item.assigneeId ?: continue
            val agent = byId[agentId] ?: continue
            OfficeTasks.patch(item.id, status = "working")
            try {
                val reply = taskTurn(vm, agent, item.title, chatIdByAgent)
                OfficeTasks.patch(
                    item.id, status = if (reply.isBlank()) "failed" else "done",
                    result = reply.trim().take(600)
                )
            } catch (e: CancellationException) {
                OfficeTasks.patch(item.id, status = "failed")
                throw e
            } catch (e: Exception) {
                OfficeTasks.patch(item.id, status = "failed")
            }
        }
    }

    /** One agent doing one piece of real work from the meeting, in its own throwaway chat. */
    private suspend fun taskTurn(
        vm: ChatViewModel, agent: RoleAgent, title: String, chatIdByAgent: MutableMap<String, String>
    ): String {
        selectMeetingChat(vm, agent, chatIdByAgent)
        val guide = (agent.instructionsBlock() ?: "") +
            "\n\n[Office task from a meeting: from the app, not written by the user.]\n" +
            "Your task: $title\n\nDo this task now in this chat (use your tools and files when the task needs them). " +
            "When you are done, reply with a short report: what you did, what you verified, and anything unfinished or blocked."
        withTimeoutOrNull(5_000) { vm.isLoadingConversation.first { !it } }
        val baselineIds = baselineAssistantIds(vm)
        vm.sendMessage(PromptExpansion.hidden(guide))
        val reply = awaitReply(vm, endTimeoutMs = 600_000, baselineIds = baselineIds)
        return reply.trim()
    }

    /** The host's closing turn: summary, decisions and action items (JSON), parsed leniently. */
    private suspend fun minutes(
        vm: ChatViewModel, host: RoleAgent, session: Session, participants: List<RoleAgent>,
        chatIdByAgent: MutableMap<String, String>
    ): Triple<String, List<String>, List<Pair<String, String>>> {
        selectMeetingChat(vm, host, chatIdByAgent)
        val names = participants.joinToString(", ") { it.displayName.ifBlank { it.name } }
        val guide = (host.instructionsBlock() ?: "") +
            "\n\n[Office meeting minutes: from the app, not written by the user.]\n" +
            "Meeting topic: ${session.topic}\n\nTranscript:\n" +
            session.transcript.joinToString("\n") { "${it.speakerName}: ${it.text}" } +
            "\n\nClose the meeting. Reply with ONLY one JSON object, no fences: " +
            "{\"summary\": \"2-3 sentences: what was discussed and decided\", " +
            "\"decisions\": [\"one line per decision\"], " +
            "\"actionItems\": [{\"title\": \"concrete next step\", \"assignee\": \"<participant name from: $names>\"}]}"
        withTimeoutOrNull(5_000) { vm.isLoadingConversation.first { !it } }
        val baselineIds = baselineAssistantIds(vm)
        vm.sendMessage(PromptExpansion.hidden(guide))
        val reply = awaitReply(vm, baselineIds = baselineIds)

        val start = reply.indexOf('{')
        val end = reply.lastIndexOf('}')
        if (start < 0 || end <= start) return Triple(reply.take(600), emptyList(), emptyList())
        val o = runCatching { JSONObject(reply.substring(start, end + 1)) }.getOrNull()
            ?: return Triple(reply.take(600), emptyList(), emptyList())
        val summary = o.optString("summary").trim().ifBlank { reply.take(600) }
        val decisions = o.optJSONArray("decisions")?.let { arr ->
            (0 until arr.length()).map { arr.optString(it).trim() }.filter { it.isNotBlank() }.take(8)
        } ?: emptyList()
        val items = o.optJSONArray("actionItems")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                val item = arr.optJSONObject(i) ?: return@mapNotNull null
                val title = item.optString("title").trim()
                if (title.isBlank()) null else title to item.optString("assignee").trim()
            }.take(10)
        } ?: emptyList()
        return Triple(summary, decisions, items)
    }

    /**
     * Waits for a NEW reply (not in [baselineIds]) to finish streaming and returns its text.
     * Poll-based so a reply that never starts (backend error) fails fast instead of hanging.
     */
    private suspend fun awaitReply(
        vm: ChatViewModel, endTimeoutMs: Long = 240_000, baselineIds: Set<String> = emptySet()
    ): String {
        var started = false
        var elapsedMs = 0L
        var last = ""
        var idlePolls = 0
        while (elapsedMs < endTimeoutMs) {
            val content = vm.messages.value.lastOrNull {
                it.role == MessageRole.ASSISTANT && it.id !in baselineIds
            }?.content.orEmpty()
            if (content != last) { last = content; idlePolls = 0 } else idlePolls++
            if (vm.isStreaming.value) started = true
            if (started && !vm.isStreaming.value && idlePolls >= 4) break
            if (!started && elapsedMs > 90_000) break
            delay(250)
            elapsedMs += 250
        }
        return last
    }

    /** Assistant message ids currently in the active chat (the baseline for [awaitReply]). */
    private fun baselineAssistantIds(vm: ChatViewModel): Set<String> =
        vm.messages.value.filter { it.role == MessageRole.ASSISTANT }.map { it.id }.toSet()
}
