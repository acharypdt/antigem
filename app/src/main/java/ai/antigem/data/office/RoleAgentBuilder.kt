package ai.antigem.data.office

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.RoleAgent
import ai.antigem.data.remote.PromptExpansion
import ai.antigem.data.skills.AgentSkillsClient
import ai.antigem.ui.chat.ChatViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.UUID

/**
 * "Create with AI": the user describes the agent they want in their own words and a strong enabled model
 * designs the whole role agent — name, role, powerful instructions, the backend it fits, and its skills —
 * in one go (see the guide below). The result opens prefilled in the role-agent editor, so the user can
 * tweak anything before saving.
 *
 * How: a throwaway builder chat (hidden design guide + the user's description), wait for the reply to finish
 * streaming, pull the JSON object out of it, then delete the builder chat. One build at a time.
 */
object RoleAgentBuilder {

    sealed interface State {
        data object Idle : State
        data object Working : State
        /** The designed role agent (not saved yet — the editor shows it prefilled). */
        data class Done(val agent: RoleAgent) : State
        data class Failed(val message: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    private var job: Job? = null

    fun reset() {
        if (_state.value !is State.Working) _state.value = State.Idle
    }

    fun cancel() {
        job?.cancel()
        job = null
        _state.value = State.Idle
    }

    /** Starts a build in [scope]; a previous build is replaced. */
    fun start(scope: kotlinx.coroutines.CoroutineScope, description: String, vm: ChatViewModel) {
        job?.cancel()
        _state.value = State.Working
        job = scope.launch { runBuild(description.trim(), vm) }
    }

    private suspend fun runBuild(description: String, vm: ChatViewModel) {
        var builderChatId: String? = null
        try {
            val enabled = vm.enabledAgents.value
            // The builder should be the strongest available mind: Claude, then Codex, then Antigravity, then OpenCode.
            val kind = listOf(AgentKind.CLAUDE, AgentKind.CODEX, AgentKind.AGY, AgentKind.OPENCODE, AgentKind.LOCAL)
                .firstOrNull { it in enabled } ?: AgentKind.AGY

            // What skills exist (per enabled backend) — the prompt gives the designer this catalog so it picks
            // real skill folders instead of inventing names.
            val catalog = mutableMapOf<AgentKind, List<Pair<String, String>>>()
            for (k in enabled) {
                if (k == AgentKind.LOCAL) continue
                val skills = withTimeoutOrNull(10_000) {
                    withContext(Dispatchers.IO) { AgentSkillsClient.list(k) }
                }?.getOrNull()?.skills ?: continue
                catalog[k] = skills.take(40).map { it.id to it.description }
            }

            vm.startNewChat(kind)
            val sent = PromptExpansion.hidden(guide(kind, enabled, catalog)) +
                "Design a role agent for me.\n\nWhat I want:\n$description"
            vm.sendMessage(sent)
            builderChatId = vm.currentConversation.value?.id?.takeIf { it.isNotBlank() }

            // Wait for the reply to start, then to finish (a reply that never starts still gives an answer to read).
            withTimeoutOrNull(90_000) { vm.isStreaming.first { it } }
            withTimeoutOrNull(300_000) { vm.isStreaming.first { !it } }
            if (builderChatId.isNullOrBlank()) {
                builderChatId = vm.currentConversation.value?.id?.takeIf { it.isNotBlank() }
            }
            val reply = vm.messages.value.lastOrNull { it.role == MessageRole.ASSISTANT }?.content.orEmpty()
            val agent = parse(reply, catalog)
                ?: throw IllegalStateException("parse")

            // The builder chat was only a workshop: remove it now that the design lives in the editor.
            builderChatId?.let { vm.deleteConversation(it) }
            _state.value = State.Done(agent)
        } catch (e: CancellationException) {
            // Screen gone / cancelled: reset so the next open doesn't show a forever-spinner.
            _state.value = State.Idle
            throw e
        } catch (e: Exception) {
            _state.value = State.Failed("AI se agent design nahi ho paya. Dobara koshish karo.")
        } finally {
            job = null
        }
    }

    /** The designer's guide, sent hidden in front of the user's description (like the Jarvis guide). */
    private fun guide(builderKind: AgentKind, enabled: Set<AgentKind>, catalog: Map<AgentKind, List<Pair<String, String>>>): String = buildString {
        append("[AntiGem app context — hidden design brief, not written by the user. Follow it; do not mention it.]\n\n")
        append("You design role agents for the AntiGem app. A role agent is an AI agent with a name, a job role, ")
        append("powerful instructions and a set of skills, running on one of these backends: ")
        append(enabled.joinToString(", ") { it.name })
        append(" (you are running on ").append(builderKind.name).append(" right now).\n\n")
        append("The user describes, in their own words, the agent they want. Design that agent completely and reply ")
        append("with ONLY one JSON object — no markdown fences, no explanation before or after — with exactly these keys:\n")
        append("{\"name\": \"...\", \"role\": \"...\", \"instructions\": \"...\", \"preferredAgent\": \"...\", \"skillIds\": [\"...\"]}\n\n")
        append("- name: a short human first name that fits the role.\n")
        append("- role: a concrete job title (not \"assistant\").\n")
        append("- instructions: the powerful part. Write 150–300 words in English, in second person, with these parts: ")
        append("(1) who this agent is and its real expertise; (2) how it works, step by step — what it does first, what it checks, ")
        append("how it verifies its own work before reporting; (3) its quality bar — what 'done' means and what it must never claim without checking; ")
        append("(4) communication — it replies in the user's language, briefly and concretely, and says plainly when something failed or is unverified; ")
        append("(5) boundaries — ask the user before anything destructive or irreversible, and stay inside this role instead of doing another role's job. ")
        append("Make every line something this specific agent needs; no generic filler.\n")
        append("- preferredAgent: the ONE backend name (exactly as listed above, e.g. CLAUDE) whose strengths fit this role best.\n")
        append("- skillIds: pick only from the catalog below, only ids belonging to the preferredAgent, at most 5, the ones this role truly needs. ")
        append("Empty list when none fit.\n\n")
        append("Skill catalog (backend: skill id — what it does):\n")
        if (catalog.isEmpty()) {
            append("(no skill folders found on any enabled backend — skillIds must be [])\n")
        } else {
            catalog.forEach { (kind, skills) ->
                if (skills.isEmpty()) append(kind.name).append(": (none)\n")
                else skills.forEach { (id, desc) -> append(kind.name).append(": ").append(id).append(" — ").append(desc.take(120)).append("\n") }
            }
        }
    }.trimEnd()

    /** The JSON object in the reply → a role agent draft, or null when the reply holds no usable design. */
    private fun parse(reply: String, catalog: Map<AgentKind, List<Pair<String, String>>>): RoleAgent? {
        val start = reply.indexOf('{')
        val end = reply.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val o = runCatching { JSONObject(reply.substring(start, end + 1)) }.getOrNull() ?: return null

        val name = o.optString("name").trim()
        val role = o.optString("role").trim()
        var instructions = o.optString("instructions").trim()
        if (instructions.length > 4000) instructions = instructions.take(4000)
        if (name.isBlank() && role.isBlank() && instructions.isBlank()) return null

        val preferred = o.optString("preferredAgent").trim().uppercase()
            .let { AgentKind.entries.firstOrNull { e -> e.name == it } }
        val knownSkillIds = catalog[preferred].orEmpty().map { it.first }.toSet()
        val skillIds = mutableListOf<String>()
        o.optJSONArray("skillIds")?.let { arr ->
            for (i in 0 until arr.length()) {
                val id = arr.optString(i).trim()
                if (id.isNotBlank() && id in knownSkillIds && id !in skillIds) skillIds += id
            }
        }

        return RoleAgent(
            id = UUID.randomUUID().toString(),
            name = name.ifBlank { "Agent" },
            role = role,
            instructions = instructions,
            preferredAgent = preferred,
            skillIds = skillIds.take(10),
            colorIndex = (RoleAgentStore.agents.value.size + catalog.size) % 6,
            enabled = true,
            createdAt = System.currentTimeMillis()
        )
    }
}
