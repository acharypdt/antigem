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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** One thing a meeting decided someone should do, shown on the office task board. */
data class OfficeActionItem(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    /** The role agent it was assigned to (name matched at meeting end), or null when unclear. */
    val assigneeId: String? = null,
    val done: Boolean = false
)

/** The office task board: action items meetings produced (persisted). */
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
                    done = o.optBoolean("done", false)
                )
            }
        }.getOrDefault(emptyList())
        sp = p
    }

    fun add(items: List<OfficeActionItem>) {
        if (items.isEmpty()) return
        save(_tasks.value + items)
    }

    fun setDone(id: String, done: Boolean) = save(_tasks.value.map { if (it.id == id) it.copy(done = done) else it })

    private fun save(list: List<OfficeActionItem>) {
        _tasks.value = list
        val arr = JSONArray()
        list.forEach { t ->
            arr.put(JSONObject().put("id", t.id).put("title", t.title).put("assignee", t.assigneeId ?: "").put("done", t.done))
        }
        sp?.edit()?.putString("tasks", arr.toString())?.apply()
    }
}

/**
 * Office meetings (the workflow Hermes3D's meeting-room spec describes, inside AntiGem): enabled role agents
 * gather at the meeting table and discuss a topic turn by turn, each in its own role (hidden instructions +
 * the transcript so far), the user can interject, and the host closes with minutes — summary, decisions and
 * action items (which land on the office task board).
 *
 * Each speaking turn is a short throwaway chat on that agent's backend (RoleAgentBuilder's pattern), deleted
 * right after its reply is collected. One meeting at a time.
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

    /** What the user types into a running meeting; drained into the transcript before the next turn. */
    private val pendingUser = mutableListOf<String>()

    private var job: Job? = null

    val isRunning: Boolean get() = _state.value is State.Running

    /** The host: a participant whose role/name smells like management, else the first participant. */
    fun hostOf(participants: List<RoleAgent>): RoleAgent =
        participants.firstOrNull { p ->
            val s = (p.role + " " + p.name).lowercase()
            listOf("manager", "ceo", "chief", "head", "lead", "planner").any { it in s }
        } ?: participants.first()

    fun start(scope: CoroutineScope, vm: ChatViewModel, topic: String, participants: List<RoleAgent>) {
        job?.cancel()
        pendingUser.clear()
        val host = hostOf(participants)
        val session = Session(topic = topic.trim(), participantIds = participants.map { it.id }, hostId = host.id)
        _state.value = State.Running(session)
        job = scope.launch { runMeeting(vm, session, participants, host) }
    }

    /** The user's line in a running meeting (spoken next, before the following agent turn). */
    fun say(text: String) {
        val t = text.trim()
        if (t.isNotBlank()) synchronized(pendingUser) { pendingUser += t }
    }

    /** Ends the meeting now (transcript kept in Done without minutes generation). */
    fun endNow() {
        val s = _state.value as? State.Running ?: return
        job?.cancel()
        job = null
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

    private suspend fun runMeeting(vm: ChatViewModel, session: Session, participants: List<RoleAgent>, host: RoleAgent) {
        var current = session
        try {
            val byId = participants.associateBy { it.id }
            // Host opens, then two rounds over everyone (host first), user lines woven in between turns.
            for (round in 1..2) {
                val order = listOf(host) + participants.filter { it.id != host.id }
                for (speaker in order) {
                    current = drainUser(current)
                    _state.value = State.Running(current.copy(round = round, currentSpeakerId = speaker.id))
                    val text = turn(vm, speaker, current)
                    if (text.isNotBlank()) {
                        current = current.copy(
                            transcript = current.transcript + Msg(speaker.id, speaker.displayName.ifBlank { "Agent" }, text),
                            currentSpeakerId = null
                        )
                        _state.value = State.Running(current)
                    }
                }
            }
            current = drainUser(current)
            // The host closes: minutes + decisions + action items as JSON.
            _state.value = State.Running(current.copy(currentSpeakerId = host.id))
            val (summary, decisions, items) = minutes(vm, host, current, participants)
            _state.value = State.Running(current.copy(currentSpeakerId = null))
            OfficeTasks.add(items.map { (title, assigneeName) ->
                val assignee = participants.firstOrNull {
                    it.displayName.equals(assigneeName, ignoreCase = true) || it.name.equals(assigneeName, ignoreCase = true)
                } ?: participants.firstOrNull { it.name.contains(assigneeName, ignoreCase = true) && assigneeName.isNotBlank() }
                OfficeActionItem(title = title, assigneeId = assignee?.id)
            })
            _state.value = State.Done(current, summary, decisions)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.value = State.Done(current, summary = "", decisions = emptyList())
        } finally {
            job = null
        }
    }

    /** One agent's speaking turn in its own throwaway chat; the reply text (chat deleted afterwards). */
    private suspend fun turn(vm: ChatViewModel, speaker: RoleAgent, session: Session): String {
        val kind = speaker.preferredAgent?.takeIf { it in vm.enabledAgents.value }
            ?: vm.enabledAgents.value.firstOrNull { it != AgentKind.LOCAL } ?: AgentKind.AGY
        vm.startNewChat(kind)
        val context = buildString {
            append("Meeting topic: ").append(session.topic).append("\n\n")
            if (session.transcript.isEmpty()) {
                append("You are the first to speak. Open with your role's view on this topic.\n")
            } else {
                append("So far in this meeting:\n")
                append(session.transcript.takeLast(14).joinToString("\n") { "${it.speakerName}: ${it.text}" })
                append("\n\nNow it is your turn. Speak in your role, build on what was said, ")
                append("add what only your role would know, and disagree openly when your role would. ")
                append("2–5 sentences. Plain speech, no headings, no lists.\n")
            }
        }
        val guide = (speaker.instructionsBlock() ?: "") + "\n\n[Office meeting: from the app, not written by the user.]\n" + context
        vm.sendMessage(PromptExpansion.hidden(guide))
        val chatId = vm.currentConversation.value?.id?.takeIf { it.isNotBlank() }
        val reply = awaitReply(vm)
        chatId?.let { vm.deleteConversation(it) }
        return reply.trim()
    }

    /** The host's closing turn: summary, decisions and action items (JSON), parsed leniently. */
    private suspend fun minutes(
        vm: ChatViewModel, host: RoleAgent, session: Session, participants: List<RoleAgent>
    ): Triple<String, List<String>, List<Pair<String, String>>> {
        val kind = host.preferredAgent?.takeIf { it in vm.enabledAgents.value }
            ?: vm.enabledAgents.value.firstOrNull { it != AgentKind.LOCAL } ?: AgentKind.AGY
        vm.startNewChat(kind)
        val names = participants.joinToString(", ") { it.displayName.ifBlank { it.name } }
        val guide = (host.instructionsBlock() ?: "") +
            "\n\n[Office meeting minutes: from the app, not written by the user.]\n" +
            "Meeting topic: ${session.topic}\n\nTranscript:\n" +
            session.transcript.joinToString("\n") { "${it.speakerName}: ${it.text}" } +
            "\n\nClose the meeting. Reply with ONLY one JSON object, no fences: " +
            "{\"summary\": \"2-3 sentences: what was discussed and decided\", " +
            "\"decisions\": [\"one line per decision\"], " +
            "\"actionItems\": [{\"title\": \"concrete next step\", \"assignee\": \"<participant name from: $names>\"}]}"
        vm.sendMessage(PromptExpansion.hidden(guide))
        val chatId = vm.currentConversation.value?.id?.takeIf { it.isNotBlank() }
        val reply = awaitReply(vm)
        chatId?.let { vm.deleteConversation(it) }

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

    /** Waits for the active chat's reply to finish streaming and returns its last assistant text. */
    private suspend fun awaitReply(vm: ChatViewModel): String {
        withTimeoutOrNull(90_000) { vm.isStreaming.first { it } }
        withTimeoutOrNull(240_000) { vm.isStreaming.first { !it } }
        return vm.messages.value.lastOrNull { it.role == MessageRole.ASSISTANT }?.content.orEmpty()
    }
}
