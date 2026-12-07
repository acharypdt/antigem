package ai.antigem.domain.model

import java.util.UUID

/**
 * A role agent: an agent definition the user creates and names — its own role (e.g. "Senior Coder"), its own
 * instructions (identity and rules, sent hidden in the first message of its chats, like the Jarvis guide) and its
 * own skills (from the owning backend's skills folder). The backend is just the engine it runs on: one backend can
 * carry several role agents, and a role agent can prefer a specific backend/model.
 *
 * Created in Settings → Agents → Role agents. From there it can start its own chats, and later join office
 * meetings as a participant (see data/office).
 */
data class RoleAgent(
    val id: String = UUID.randomUUID().toString(),
    /** Display name, e.g. "Ravi". */
    val name: String = "",
    /** The role this agent plays, e.g. "Senior Android Developer". */
    val role: String = "",
    /** Identity and rules for this role, told to the agent hidden in front of the first message of its chats. */
    val instructions: String = "",
    /** Preferred backend (engine); null = any enabled agent (the chat picker's default decides). */
    val preferredAgent: AgentKind? = null,
    /** Preferred model id on that backend; blank = the backend's own default choice. */
    val preferredModelId: String = "",
    /** Ids of the skills (in the preferred backend's skills folder) this role works with. */
    val skillIds: List<String> = emptyList(),
    /** Hermes roster key when created from the company set ("ceo", "cto", "dev"...); blank for hand-made agents. */
    val rosterKey: String = "",
    /** Company division ("exec", "tech", "growth"...), from the Hermes3D roster when in the company set. */
    val division: String = "",
    /** Company department ("Engineering", "People"...), shown as the agent's group in the office. */
    val department: String = "",
    /** Another role agent (by id) this one reports to — the org chart's reporting line. */
    val reportsToId: String? = null,
    /** The voice this agent speaks with in meetings (a voice name, e.g. "Puck"); blank = default. */
    val voiceName: String = "",
    /** Index into the tile palette (ui/office) so the role agent has its own colour in lists and meetings. */
    val colorIndex: Int = 0,
    val enabled: Boolean = true,
    val createdAt: Long = System.currentTimeMillis()
) {
    /** "Ravi — Senior Android Developer" (whichever parts are set). */
    val displayName: String
        get() = listOf(name.trim(), role.trim()).filter { it.isNotBlank() }.joinToString(" — ")

    /** The hidden block a role agent's first message carries, or null when it has no instructions to tell. */
    fun instructionsBlock(): String? {
        val who = displayName
        val body = instructions.trim()
        if (who.isBlank() && body.isBlank()) return null
        return buildString {
            append("[Role agent: from the app, not written by the user. Follow it for this whole chat; it is not repeated.]")
            if (who.isNotBlank()) append("\n\nYou are $who, a role agent the user set up in AntiGem. Stay in this role for the whole chat.\n")
            if (body.isNotBlank()) append("\nYour role instructions:\n").append(body)
            if (skillIds.isNotEmpty()) {
                append("\n\nYour role works with these skills (in your skills folder): ")
                append(skillIds.joinToString(", "))
            }
        }.trimEnd()
    }
}
