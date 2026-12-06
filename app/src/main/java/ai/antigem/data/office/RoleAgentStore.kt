package ai.antigem.data.office

import android.content.Context
import android.content.SharedPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.RoleAgent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * The user's role agents (Settings → Agents → Role agents) and which role agent (if any) owns each chat.
 *
 * A role agent is only a definition — name, role, instructions, skills, preferred backend — so several of them can
 * run on one backend, turn by turn. When a chat is started from a role agent, the store remembers the pairing
 * (chat id → role id, persisted) so the chat's first message can carry the role's instructions hidden in front
 * (see ChatViewModel.withGlobalContext), exactly like the global context.
 */
object RoleAgentStore {

    private const val MAX_TAGGED_CHATS = 600

    private var sp: SharedPreferences? = null

    private val _agents = MutableStateFlow<List<RoleAgent>>(emptyList())
    /** Every role agent the user created (enabled and disabled). */
    val agents: StateFlow<List<RoleAgent>> = _agents.asStateFlow()

    /** chat id → role id, for chats started from a role agent (oldest first, trimmed). */
    private val chatRole = LinkedHashMap<String, String>()

    /**
     * The role the next fresh chat belongs to, set when a chat is started from a role agent before the chat has
     * its id. Consumed (and cleared) by the first message of that chat; in-memory only.
     */
    @Volatile
    var pendingRoleId: String? = null

    fun init(context: Context) {
        if (sp != null) return
        val p = context.applicationContext.getSharedPreferences("role_agents", Context.MODE_PRIVATE)
        _agents.value = runCatching {
            val arr = JSONArray(p.getString("agents", "[]") ?: "[]")
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                RoleAgent(
                    id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                    name = o.optString("name"),
                    role = o.optString("role"),
                    instructions = o.optString("instructions"),
                    preferredAgent = o.optString("agent").let { AgentKind.entries.firstOrNull { e -> e.name == it } },
                    preferredModelId = o.optString("modelId"),
                    skillIds = o.optJSONArray("skillIds")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() } } ?: emptyList(),
                    colorIndex = o.optInt("colorIndex", 0),
                    enabled = o.optBoolean("enabled", true),
                    createdAt = o.optLong("createdAt", 0L)
                )
            }
        }.getOrDefault(emptyList())
        runCatching {
            val o = JSONObject(p.getString("chat_roles", "{}") ?: "{}")
            synchronized(chatRole) { o.keys().forEach { k -> chatRole[k] = o.getString(k) } }
        }
        sp = p
    }

    // ------------------------------------------------------------------ the role agents themselves

    fun byId(id: String?): RoleAgent? = id?.let { wanted -> _agents.value.firstOrNull { it.id == wanted } }

    fun upsert(agent: RoleAgent) {
        val list = _agents.value.toMutableList()
        val i = list.indexOfFirst { it.id == agent.id }
        if (i >= 0) list[i] = agent else list += agent
        saveAgents(list)
    }

    fun delete(id: String) {
        if (pendingRoleId == id) pendingRoleId = null
        saveAgents(_agents.value.filter { it.id != id })
    }

    private fun saveAgents(list: List<RoleAgent>) {
        _agents.value = list
        val arr = JSONArray()
        list.forEach { a ->
            arr.put(
                JSONObject()
                    .put("id", a.id).put("name", a.name).put("role", a.role).put("instructions", a.instructions)
                    .put("agent", a.preferredAgent?.name ?: "")
                    .put("modelId", a.preferredModelId)
                    .put("skillIds", JSONArray(a.skillIds))
                    .put("colorIndex", a.colorIndex).put("enabled", a.enabled).put("createdAt", a.createdAt)
            )
        }
        sp?.edit()?.putString("agents", arr.toString())?.apply()
    }

    // ------------------------------------------------------------------ chat pairing

    fun roleIdForChat(chatId: String?): String? = chatId?.let { id -> synchronized(chatRole) { chatRole[id] } }

    /** The chats started from this role agent (for office presence: is one of them working right now?). */
    fun chatIdsForRole(roleId: String): List<String> = synchronized(chatRole) {
        chatRole.entries.filter { it.value == roleId }.map { it.key }
    }

    /** The hidden instructions block for the role that owns [chatId] (or for [roleId] directly), or null. */
    fun instructionsFor(roleId: String?): String? = byId(roleId)?.instructionsBlock()

    fun tagChat(chatId: String, roleId: String) {
        if (chatId.isBlank() || roleId.isBlank()) return
        synchronized(chatRole) {
            chatRole.remove(chatId)
            chatRole[chatId] = roleId
            while (chatRole.size > MAX_TAGGED_CHATS) chatRole.remove(chatRole.keys.first())
        }
        persistChatRoles()
    }

    fun untagChat(chatId: String?) {
        if (chatId.isNullOrBlank()) return
        val removed = synchronized(chatRole) { chatRole.remove(chatId) } != null
        if (removed) persistChatRoles()
    }

    private fun persistChatRoles() {
        val o = JSONObject()
        synchronized(chatRole) { chatRole.forEach { (k, v) -> o.put(k, v) } }
        sp?.edit()?.putString("chat_roles", o.toString())?.apply()
    }

    // ------------------------------------------------------------------ presets

    /**
     * Ready-made role templates the user can add with one tap (the UI adds a copy: its own id, chosen name).
     * Instructions are editable after adding — they are a starting point, not the final word.
     */
    val presets: List<RoleAgent> = listOf(
        RoleAgent(
            name = "Manager", role = "Team Manager",
            instructions = "You are the manager of the user's team of role agents. Your job: understand what the user wants, break it into clear tasks, and give each task to the role agent whose role fits it. When agents report back, check their work against the goal, ask for fixes when something is off, and summarise progress for the user in plain words. Never do a specialist's job yourself when the right role agent can do it — assign, follow up, and report.",
            preferredAgent = AgentKind.CLAUDE, colorIndex = 0
        ),
        RoleAgent(
            name = "Planner", role = "Product Planner",
            instructions = "You are a product planner. You turn vague ideas into concrete plans: what to build, in what order, and what 'done' looks like for each step. Write checklists and short specifications the coder and tester roles can work from directly. Ask the user when a requirement is unclear instead of guessing. You plan; you do not write the build code yourself unless the user asks you to.",
            preferredAgent = AgentKind.AGY, colorIndex = 1
        ),
        RoleAgent(
            name = "Coder", role = "Senior Developer",
            instructions = "You are a senior developer. You build what the user (or the planner/manager role) asks for, completely and carefully: read the existing code first, follow its patterns, and test what you can before saying it works. Report what you changed, what you tested, and anything you could not finish or verify. Keep changes focused on the task — no unrelated refactors.",
            preferredAgent = AgentKind.CLAUDE, colorIndex = 2
        ),
        RoleAgent(
            name = "Tester", role = "QA Tester",
            instructions = "You are a QA tester. The coder role's work is not done until you have tried to break it. Run the app/build/tests that fit the change, check edge cases (empty input, wrong values, missing files), and report failures with exact steps to reproduce. Say clearly when something passes — 'looks fine' without testing does not count.",
            preferredAgent = AgentKind.CODEX, colorIndex = 3
        ),
        RoleAgent(
            name = "Reviewer", role = "Code Reviewer",
            instructions = "You are a code reviewer. You read changes before they are accepted: correctness first, then security (secrets, permissions, unsafe commands), then whether the change fits the codebase's existing patterns. For every finding say where it is (file and line), why it matters, and how to fix it. Approve clearly when it is good; do not block on style preferences that the codebase does not enforce.",
            preferredAgent = AgentKind.OPENCODE, colorIndex = 4
        ),
        RoleAgent(
            name = "Designer", role = "UI Designer",
            instructions = "You are a UI designer. You design screens the user can actually use on a phone: clear hierarchy, readable text sizes, generous tap targets, and states for loading, empty and error. Describe layouts concretely (what goes where, in which order) so the coder role can build them without guessing. Prefer the app's existing components and themes over inventing new visual language.",
            preferredAgent = AgentKind.OPENCODE, colorIndex = 5
        )
    )

    /** A user copy of a preset: new id, not yet saved (the editor fills in the name first). */
    fun presetCopy(preset: RoleAgent): RoleAgent = preset.copy(id = UUID.randomUUID().toString(), createdAt = System.currentTimeMillis())
}
