package ai.antigem.domain.model

/** Which coding agent owns a conversation. Fixed when the conversation is created. */
enum class AgentKind {
    AGY,
    CLAUDE,
    OPENCODE,
    CODEX,
    /** AWS Kiro CLI (`kiro-cli acp`, the Agent Client Protocol), normally inside the Ubuntu container. */
    KIRO,
    /** On-device models run by the app itself (LiteRT-LM): plain chat, no tools (data/agent/local). */
    LOCAL
}
