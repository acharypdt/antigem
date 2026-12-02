package ai.antigem.domain.chat

import ai.antigem.domain.model.ArtifactSnapshot
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChoiceQuestionnaire
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ChatTurn
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.TokenUsage
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import ai.antigem.domain.model.TurnBlock
import exa.language_server_pb.AgentMessage
import exa.language_server_pb.AgentStateUpdate
import exa.language_server_pb.CascadeRunStatus
import exa.language_server_pb.MessageDeliveryStrategy
import exa.language_server_pb.PendingAgentMessagesUpdate
import exa.language_server_pb.CortexErrorDetails
import exa.language_server_pb.CortexStepErrorMessage
import exa.language_server_pb.CortexStepStatus
import exa.language_server_pb.CortexStepType
import exa.language_server_pb.CortexStepUserInput
import exa.language_server_pb.Duration
import exa.language_server_pb.ExecutorTerminationReason
import exa.language_server_pb.Step
import exa.language_server_pb.Timestamp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import ai.antigem.i18n.L

/**
 * Deterministic State Engine for AGY Hub Conversations.
 *
 * Consumes type-safe Square Wire Protobuf models (AgentStateUpdate, Step, etc.)
 * with a two-tier turn cache:
 * 1. Completed historical turns (immutable, zero re-parsing on live updates).
 * 2. Active turn steps (sparse stepIndex map, O(1) cumulative replacement).
 */
class TrajectoryEngine {

    companion object {
        const val CLIENT_MSG_TAG_PREFIX = "client_msg:"

        /** A generic tool's result text names a shell command's exit code ("Command exited with code 3."). */
        private val GENERIC_EXIT_CODE = Regex("Command exited with code (-?\\d+)")

        /** An MCP result whose picture the hub saved to a file: "[Resource offloaded to file:///…/media_0.png]". */
        private val OFFLOADED_IMAGE = Regex("\\[Resource offloaded to (file://[^\\]\\s]+\\.(?:png|jpe?g|webp|gif))\\]", RegexOption.IGNORE_CASE)
        private val IMAGE_PATH = Regex(".*\\.(?:png|jpe?g|webp|gif)$", RegexOption.IGNORE_CASE)

        /** The header the hub puts before an agent message: "[Message] timestamp=… sender=…". */
        private val MESSAGE_HEADER = Regex("^\\[Message\\][^\\n]*\\n?")

        /** The lines a hub result starts with: "Created At: …", "Completed At: …" (and the blank line after). */
        private val TIMING_HEADER = Regex("^(?:(?:Created|Completed) At: [^\\n]*\\n)+\\n?")

        /** "Path" in a tool call's JSON arguments. */
        private val ARG_PATH = Regex("\"Path\"\\s*:\\s*\"([^\"]+)\"")

        /** Code actions the engine already draws with their own branch (extractToolCallFromStep). */
        private val CODE_ACTION_TOOLS_WITH_CARDS = setOf("write_to_file", "replace_file_content", "multi_replace_file_content")

        /** Cards about a file or folder: they show its path. */
        private val FILE_TOOL_TYPES = setOf(ToolType.VIEW_FILE, ToolType.EDIT_FILE, ToolType.LIST_DIR, ToolType.GREP_SEARCH, ToolType.FIND)

        /** A background task's id as the hub names the sender of its result. */
        private val TASK_ID = Regex("task-\\d+")

        /** Steps the agent keeps for itself. */
        private val INTERNAL_STEP_TYPES = setOf(
            CortexStepType.CORTEX_STEP_TYPE_EPHEMERAL_MESSAGE, CortexStepType.CORTEX_STEP_TYPE_FINISH,
            CortexStepType.CORTEX_STEP_TYPE_SUGGESTED_RESPONSES, CortexStepType.CORTEX_STEP_TYPE_PLAN_INPUT,
            CortexStepType.CORTEX_STEP_TYPE_DUMMY, CortexStepType.CORTEX_STEP_TYPE_CIDER_AGENT_DUMMY,
            CortexStepType.CORTEX_STEP_TYPE_CONVERSATION_HISTORY, CortexStepType.CORTEX_STEP_TYPE_KNOWLEDGE_ARTIFACTS,
            CortexStepType.CORTEX_STEP_TYPE_DIRECTORY_RULES
        )
    }

    /**
     * The pictures of each tool step, kept while the step is the same object: a chat is rebuilt often, and its
     * screenshots need not be read (and stored) again each time.
     */
    private val toolImageCache = java.util.concurrent.ConcurrentHashMap<Int, Pair<Step, List<ChatAttachment>>>()

    /** Model enum name → display name for the usage pill under a reply (set by the AGY backend from its model list). */
    var modelDisplayName: (String) -> String = { it }

    private val _turns = MutableStateFlow<List<ChatTurn>>(emptyList())
    val turns: StateFlow<List<ChatTurn>> = _turns.asStateFlow()

    private val _artifacts = MutableStateFlow<List<ArtifactSnapshot>>(emptyList())
    val artifacts: StateFlow<List<ArtifactSnapshot>> = _artifacts.asStateFlow()

    // Tier 1: Immutable cache of finished turns (Turns 0 to N-1)
    private val completedTurns = mutableListOf<ChatTurn>()

    // Tier 2: Sparse step map for the active turn currently receiving live chunks
    private val activeStepsMap = LinkedHashMap<Int, Step>()

    /**
     * The blocks of each active step, by step object: a frame replaces only the steps that changed, so the others are
     * not extracted again (their text, tool output, pictures). Rebuilt with only the current steps every time the
     * turns are read, so replaced steps never pile up.
     */
    private class StepBlocks(
        val stepIndex: Int, val streaming: Boolean, val responded: Boolean, val trajectoryId: String,
        /** What was known of the step's detail when its blocks were made ([detailState]): they are made again when it changes. */
        val detail: Int,
        val blocks: List<TurnBlock>
    )
    @Volatile private var stepBlocksCache = java.util.IdentityHashMap<Step, StepBlocks>()

    /**
     * The message made from each turn last time, by turn object: finished turns don't change, so their messages (and
     * their joined text) are made once and the very same objects go to the UI again, which then skips them.
     */
    @Volatile private var messageCache = java.util.IdentityHashMap<ChatTurn, ChatMessage>()

    /** When a user step without a timestamp was first seen, so its time doesn't move on every frame. */
    private val firstSeenAt = java.util.concurrent.ConcurrentHashMap<Int, Long>()

    val userRespondedStepIndices = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()

    var trajectoryId: String = ""
        private set
    var conversationId: String = ""
        private set
    var isRunning: Boolean = false
        private set
    var isWaitingInteraction: Boolean = false
        private set

    private var activeTurnStartStep: Int = 0
    private var pendingUserTurn: ChatTurn.User? = null

    /** Last frame's `fully_idle`: nothing (model, subagents, background work) is running in the conversation. */
    var fullyIdle: Boolean = true
        private set
    /** The trajectory's step count as the daemon last reported it. */
    var totalStepsLength: Int = 0
        private set

    /** The hub's latest context window reading for the chat (`/context`); null until it sent one. */
    var contextUsage: exa.language_server_pb.ContextWindowUsage? = null
        private set
    // checkpoint steps seen; the ones that arrived live (not with the chat's history) wait in liveCheckpoints
    private val seenCheckpoints = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
    @Volatile
    private var liveCheckpoints = 0

    // checkpoints' full data by step: the live stream sends a checkpoint step without its summary and counts
    private val checkpointDetails = java.util.concurrent.ConcurrentHashMap<Int, exa.language_server_pb.CortexStepCheckpoint>()
    private val checkpointDetailsAsked = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()

    /**
     * Steps the live stream sent without their detail: it asks for the hub's PROD_UI verbosity, which leaves out an
     * edit's diff, a viewed file's content and a picture's data. Their cards say so ([ToolCall.detailPending]), and only
     * a card the user opens reads its one step in full ([askFullStep], [applyFullStep]): opening a long chat reads
     * nothing more, and only the steps looked at are kept.
     */
    private val fullSteps = java.util.concurrent.ConcurrentHashMap<Int, Step>()
    // the stream's copy of each such step as a fingerprint ([stepKey]): a full copy is used only for the very same step
    private val slimStepKeys = java.util.concurrent.ConcurrentHashMap<Int, String>()
    private val fullStepsAsked = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
    // steps whose full copy has nothing more either (by [stepKey]): their cards stop waiting for it
    private val noDetailSteps = java.util.concurrent.ConcurrentHashMap<Int, String>()

    /** True once per step, when its full copy is to be read now (false: already asked, or the stream sent it whole). */
    fun askFullStep(stepIndex: Int): Boolean =
        slimStepKeys.containsKey(stepIndex) && !fullSteps.containsKey(stepIndex) && fullStepsAsked.add(stepIndex)

    /** Reading a step's full copy failed: opening its card again tries again. */
    fun forgetFullStepAsk(stepIndex: Int) {
        fullStepsAsked.remove(stepIndex)
    }

    /**
     * A step's full copy arrived: of [candidates], the one that is the same step as the stream's (same [stepKey]) and
     * really has its detail is kept, and the card shows the diff / file / picture now. When none does (the hub has
     * nothing more, or sent another step) the card stops waiting. False when the step is not one without its detail
     * (the chat moved on). Only that step's blocks are made again: a finished turn is replaced in place (never added or
     * removed, as in [applyCheckpointDetails]); the running turn drops the cached blocks of that one step and is
     * rebuilt when it is next read.
     */
    fun applyFullStep(stepIndex: Int, candidates: List<Step>): Boolean {
        val key = slimStepKeys[stepIndex] ?: return false
        val step = candidates.firstOrNull { !isSlimStep(it) && stepKey(it) == key }
        if (step != null) fullSteps[stepIndex] = step else noDetailSteps[stepIndex] = key
        // the running turn: its blocks of this step are made again when it is next read (see detailState)
        if (activeStepsMap.containsKey(stepIndex)) return true
        val target = completedTurns.indexOfLast { t -> t is ChatTurn.Assistant && t.blocks.any { it.stepIndex == stepIndex } }
        if (target < 0) return true
        val turn = completedTurns[target] as ChatTurn.Assistant
        val blocks = if (step != null) {
            mutableListOf<TurnBlock>().also { extractStepBlocks(step, stepIndex, isStreaming = false, blocks = it) }
        } else {
            turn.blocks.filter { it.stepIndex == stepIndex }
                .map { b -> if (b is TurnBlock.Tool) b.copy(toolCall = b.toolCall.copy(detailPending = false)) else b }
        }
        completedTurns[target] = turn.copy(blocks = (turn.blocks.filterNot { it.stepIndex == stepIndex } + blocks).sortedBy { it.stepIndex })
        return true
    }

    /** What is known of a step's detail: 0 the stream's copy only, 1 its full copy, 2 its full copy had nothing more. */
    private fun detailState(stepIndex: Int): Int = when {
        fullSteps.containsKey(stepIndex) -> 1
        noDetailSteps.containsKey(stepIndex) -> 2
        else -> 0
    }

    /**
     * What makes a step this step: its kind and when it was made (to the nanosecond). Not its tool call's id: the live
     * stream's PROD_UI copy leaves `metadata.tool_call` out entirely, so only fields both copies carry can be compared.
     */
    private fun stepKey(step: Step): String = "${step.type}|${step.metadata?.created_at}"

    /** A finished edit without its diff, or a viewed file without content or picture: the stream left them out. */
    private fun isSlimStep(step: Step): Boolean {
        if (step.status != CortexStepStatus.CORTEX_STEP_STATUS_DONE) return false
        step.code_action?.let { return it.action_result?.edit?.diff?.unified_diff?.lines.isNullOrEmpty() }
        step.view_file?.let { return it.content.isBlank() && it.media_data == null && it.binary_data == null }
        step.generic?.result?.let { return it.result.isBlank() && it.full_output_uri.isNotBlank() }
        return false
    }

    /** Checkpoint steps whose full data is still to be read (each is returned once). */
    fun takeCheckpointsToLoad(): List<Int> = seenCheckpoints.filter { !checkpointDetails.containsKey(it) && checkpointDetailsAsked.add(it) }

    /**
     * A checkpoint step's full data arrived: its summary row shows the summary and counts now. Turns are replaced in
     * place (never added or removed), so a list being read meanwhile stays valid.
     */
    fun applyCheckpointDetails(stepIndex: Int, checkpoint: exa.language_server_pb.CortexStepCheckpoint) {
        checkpointDetails[stepIndex] = checkpoint
        stepBlocksCache = java.util.IdentityHashMap()
        for (i in completedTurns.indices) {
            val turn = completedTurns[i] as? ChatTurn.Assistant ?: continue
            if (turn.blocks.none { it is TurnBlock.Checkpoint && it.stepIndex == stepIndex }) continue
            completedTurns[i] = turn.copy(blocks = turn.blocks.flatMap { b ->
                if (b is TurnBlock.Checkpoint && b.stepIndex == stepIndex) listOfNotNull(checkpointBlock(stepIndex, checkpoint, b.createdAt)) else listOf(b)
            })
        }
    }

    /** How many compactions finished live since the last call (each makes the app re-send its context). */
    fun takeLiveCheckpoints(): Int {
        val n = liveCheckpoints
        liveCheckpoints = 0
        return n
    }

    // the daemon's message queue (`pending_agent_messages`), merged from indexed deltas like the hub web UI does
    private var pendingAgentMessages: List<AgentMessage> = emptyList()
    // `client_msg:<id>` tags seen on user-input steps: a sent message has reached the trajectory
    private val seenClientTags = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** One message waiting in the daemon's queue. */
    data class QueuedEntry(
        val id: String,
        val text: String,
        val media: List<exa.language_server_pb.Media>,
        val deliveryStrategy: MessageDeliveryStrategy,
        val tags: List<String>,
        /** Its Antigravity slash commands (scope items), sent again in front of [plainText] by "Send now". */
        val commandItems: List<exa.language_server_pb.TextOrScopeItem> = emptyList(),
        /** Its text without the commands. */
        val plainText: String = text
    )

    /** The visible messages in the daemon's queue, oldest first. */
    fun queuedMessages(): List<QueuedEntry> = pendingAgentMessages.mapNotNull { m ->
        if (m.id.isBlank() || m.hide_from_user) return@mapNotNull null
        val step = runCatching { Step.ADAPTER.decode(m.step_payload) }.getOrNull()
        val input = step?.user_input ?: return@mapNotNull null
        val text = input.items.mapNotNull { it.text.takeIf { t -> t.isNotBlank() } }.joinToString("\n").ifBlank { input.query }
        val commands = input.items.filter { it.item?.slash_command != null }
        // a queued voice-call request: what was said, not the call's prompt
        val shown = VoiceTurn.displayText(text, input.tags)
        QueuedEntry(
            m.id, if (commands.isEmpty()) shown else itemsText(input.items),
            if (shown != text) input.media.filterNot { it.mime_type.startsWith("audio/") } else input.media, m.delivery_strategy, input.tags,
            commandItems = commands, plainText = text
        )
    }

    /** A message sent with this `client_msg:` tag reached the trajectory (as a user-input step). */
    fun hasSeenClientTag(tag: String): Boolean = seenClientTags.contains(tag)

    private fun applyPendingMessagesUpdate(u: PendingAgentMessagesUpdate) {
        val len = u.total_length
        val next = arrayOfNulls<AgentMessage>(len)
        pendingAgentMessages.forEachIndexed { i, m -> if (i < len) next[i] = m }
        u.indices.forEachIndexed { k, idx -> if (idx in 0 until len && k < u.pending_agent_messages.size) next[idx] = u.pending_agent_messages[k] }
        pendingAgentMessages = next.map { it ?: AgentMessage() }
    }

    /**
     * Resets state when switching conversations.
     */
    fun reset(newConversationId: String = "", force: Boolean = false) {
        if (!force && pendingUserTurn != null && (conversationId.isBlank() || conversationId == newConversationId)) {
            if (newConversationId.isNotBlank()) {
                conversationId = newConversationId
            }
            trajectoryId = ""
            userRespondedStepIndices.clear()
            activeStepsMap.clear()
            return
        }
        conversationId = newConversationId
        trajectoryId = ""
        toolImageCache.clear()
        isRunning = false
        isWaitingInteraction = false
        fullyIdle = true
        totalStepsLength = 0
        pendingAgentMessages = emptyList()
        seenClientTags.clear()
        contextUsage = null
        seenCheckpoints.clear()
        liveCheckpoints = 0
        checkpointDetails.clear()
        checkpointDetailsAsked.clear()
        fullSteps.clear()
        slimStepKeys.clear()
        fullStepsAsked.clear()
        noDetailSteps.clear()
        taskResults.clear()
        taskPatchedTurns = java.util.IdentityHashMap()
        activeTurnStartStep = 0
        userRespondedStepIndices.clear()
        completedTurns.clear()
        activeStepsMap.clear()
        pendingUserTurn = null
        stepBlocksCache = java.util.IdentityHashMap()
        messageCache = java.util.IdentityHashMap()
        firstSeenAt.clear()
        _turns.value = emptyList()
        _artifacts.value = emptyList()
    }

    /**
     * Optimistically registers user prompt so UI feed never flickers or drops the user message
     * during the few milliseconds between sending and wire frame receipt.
     */
    fun submitUserPrompt(
        text: String,
        attachments: List<ChatAttachment> = emptyList(),
        convId: String = "",
        clientMessageId: String? = null
    ) {
        if (convId.isNotBlank()) {
            conversationId = convId
        }
        finalizeActiveTurn()
        pendingUserTurn = ChatTurn.User(
            stepIndex = totalStepsLength.coerceAtLeast(activeTurnStartStep),
            text = text,
            attachments = attachments,
            createdAt = System.currentTimeMillis(),
            clientMessageId = clientMessageId
        )
        _turns.value = getTurns()
    }

    fun cancelRunning() {
        isRunning = false
        pendingUserTurn?.let { pending ->
            val alreadyPresent = completedTurns.any { it is ChatTurn.User && it.stepIndex == pending.stepIndex }
            if (!alreadyPresent) {
                completedTurns.add(pending)
            }
        }
        pendingUserTurn = null
        _turns.value = getTurns()
    }

    fun markStepResponded(stepIndex: Int) {
        userRespondedStepIndices.add(stepIndex)
    }

    fun unmarkStepResponded(stepIndex: Int) {
        userRespondedStepIndices.remove(stepIndex)
    }

    fun optimisticUpdateStepStatus(stepIndex: Int, status: String, output: String? = null) {
        val existing = activeStepsMap[stepIndex]
        if (existing != null) {
            val protoStatus = when (status.uppercase()) {
                "DONE", "SUCCESS" -> CortexStepStatus.CORTEX_STEP_STATUS_DONE
                "RUNNING" -> CortexStepStatus.CORTEX_STEP_STATUS_RUNNING
                "ERROR", "FAILED" -> CortexStepStatus.CORTEX_STEP_STATUS_ERROR
                "WAITING", "PENDING_APPROVAL", "AWAITING_CHOICE" -> CortexStepStatus.CORTEX_STEP_STATUS_WAITING
                "CANCELED", "REJECTED", "TERMINATED" -> CortexStepStatus.CORTEX_STEP_STATUS_CANCELED
                else -> CortexStepStatus.CORTEX_STEP_STATUS_UNSPECIFIED
            }
            val updated = existing.copy(
                status = protoStatus,
                run_command = if (output != null) existing.run_command?.copy(stdout = output) ?: existing.run_command else existing.run_command
            )
            activeStepsMap[stepIndex] = updated
            _turns.value = getTurns()
        }
    }

    /**
     * Ingests typed protobuf updates directly from Square Wire StreamAgentStateUpdates.
     */
    fun ingestAgentStateUpdate(update: AgentStateUpdate): List<ChatTurn> {
        val convId = update.conversation_id.takeIf { it.isNotBlank() }
        val trajId = update.trajectory_id.takeIf { it.isNotBlank() }
        val status = update.status

        if (!convId.isNullOrBlank()) conversationId = convId
        if (!trajId.isNullOrBlank()) trajectoryId = trajId

        val executorMeta = update.main_trajectory_update?.executor_metadatas_update?.executor_metadatas?.lastOrNull()
        val liveTerminationReason = executorMeta?.termination_reason
        val executionError = executorMeta?.execution_error

        // Hub rule (main.js `kg`): a conversation is running iff its own `status` is RUNNING.
        // `executorLoopStatus` is not used by the hub for the running indicator, and a mid-run rehydration snapshot
        // only carries historical `executor_metadatas` (e.g. terminationReason=NO_TOOL_CALL from the previous turn)
        // while the current executor is still running and absent from the snapshot.
        val daemonRunning = status == CascadeRunStatus.CASCADE_RUN_STATUS_RUNNING
        val daemonIdle = status == CascadeRunStatus.CASCADE_RUN_STATUS_IDLE || update.fully_idle
        fullyIdle = update.fully_idle

        update.pending_agent_messages_update?.let { applyPendingMessagesUpdate(it) }

        val stepsUpdate = update.main_trajectory_update?.steps_update

        val effectiveSteps = stepsUpdate?.steps ?: emptyList()
        val effectiveIndices = stepsUpdate?.indices?.takeIf { it.isNotEmpty() } ?: effectiveSteps.indices.toList()
        val totalLength = stepsUpdate?.total_length ?: effectiveSteps.size
        if (stepsUpdate != null) totalStepsLength = totalLength
        for (s in effectiveSteps) {
            s.user_input?.tags?.forEach { if (it.startsWith(CLIENT_MSG_TAG_PREFIX)) seenClientTags.add(it) }
        }

        update.context_window_usage?.let { contextUsage = it }

        if (effectiveSteps.isNotEmpty()) {
            val isInitialFullSync = (effectiveIndices.firstOrNull() == 0) || (completedTurns.isEmpty() && activeStepsMap.isEmpty())
            effectiveSteps.forEachIndexed { i, st ->
                val idx = effectiveIndices.getOrNull(i) ?: return@forEachIndexed
                val done = st.status == CortexStepStatus.CORTEX_STEP_STATUS_DONE
                if (st.type == CortexStepType.CORTEX_STEP_TYPE_CHECKPOINT && st.checkpoint?.intent_only != true && done && seenCheckpoints.add(idx)) {
                    // the history (a chat opened, a reconnect) brings old ones: only a new one in a running chat counts
                    if (!isInitialFullSync) liveCheckpoints++
                }
            }
            if (isInitialFullSync) {
                ingestInitialFullSync(effectiveIndices, effectiveSteps, daemonRunning)
            } else {
                ingestIncrementalDeltas(effectiveIndices, effectiveSteps, totalLength)
            }
        }

        val frameLastStepError = update.main_trajectory_update?.last_step_error.realError()

        val terminationErrorMsg = if (daemonRunning) null else when (liveTerminationReason) {
            ExecutorTerminationReason.EXECUTOR_TERMINATION_REASON_ERROR -> {
                executionError?.takeIf { it.isNotBlank() } ?: L.chat.trajectoryEngine.executionEncounteredAnError
            }
            ExecutorTerminationReason.EXECUTOR_TERMINATION_REASON_USER_CANCELED -> {
                null
            }
            ExecutorTerminationReason.EXECUTOR_TERMINATION_REASON_MAX_INVOCATIONS -> {
                L.chat.trajectoryEngine.maximumStepLimitReachedMaxGenerator
            }
            ExecutorTerminationReason.EXECUTOR_TERMINATION_REASON_MAX_FORCED_INVOCATIONS -> {
                L.chat.trajectoryEngine.maximumForcedInvocationLimitReached
            }
            ExecutorTerminationReason.EXECUTOR_TERMINATION_REASON_MAX_TOKEN_BUDGET_EXCEEDED -> {
                L.chat.trajectoryEngine.maximumTokenBudgetExceeded
            }
            else -> null
        }

        val effectiveError = frameLastStepError ?: terminationErrorMsg?.let { msg ->
            CortexErrorDetails(
                user_error_message = msg,
                short_error = msg,
                full_error = msg
            )
        }

        val targetIdx = executorMeta?.last_step_idx?.takeIf { it >= 0 }
            ?: activeStepsMap.keys.maxOrNull()
            ?: activeTurnStartStep

        val isTargetInActiveTurn = targetIdx >= activeTurnStartStep || activeStepsMap.containsKey(targetIdx)

        if (effectiveError != null && isTargetInActiveTurn) {
            val existingStep = activeStepsMap[targetIdx]
            if (existingStep != null && (existingStep.error_message?.error.realError() != null || existingStep.error.realError() != null)) {
                val curErr = existingStep.error_message?.error ?: existingStep.error
                val baseErr = curErr ?: effectiveError
                val enrichedErr = baseErr.copy(
                    full_error = if (curErr?.full_error.isNullOrBlank()) effectiveError.full_error else curErr?.full_error ?: "",
                    short_error = if (curErr?.short_error.isNullOrBlank()) effectiveError.short_error else curErr?.short_error ?: "",
                    user_error_message = if (curErr?.user_error_message.isNullOrBlank()) effectiveError.user_error_message else curErr?.user_error_message ?: "",
                    error_code = curErr?.error_code ?: effectiveError.error_code,
                    error_id = if (curErr?.error_id.isNullOrBlank()) effectiveError.error_id else curErr?.error_id ?: ""
                )
                activeStepsMap[targetIdx] = existingStep.copy(
                    error_message = CortexStepErrorMessage(error = enrichedErr, should_show_user = true),
                    error = enrichedErr
                )
            } else if (activeStepsMap.none { (_, s) -> s.error_message?.error.realError() != null || s.error.realError() != null || s.type == CortexStepType.CORTEX_STEP_TYPE_ERROR_MESSAGE }) {
                val newErrorStep = Step(
                    type = CortexStepType.CORTEX_STEP_TYPE_ERROR_MESSAGE,
                    status = CortexStepStatus.CORTEX_STEP_STATUS_DONE,
                    error_message = CortexStepErrorMessage(error = effectiveError, should_show_user = true),
                    error = effectiveError
                )
                activeStepsMap[targetIdx] = newErrorStep
            }
        }

        isRunning = daemonRunning

        if (daemonIdle && effectiveSteps.isNotEmpty()) {
            val p = pendingUserTurn
            if (p == null || p.clientMessageId.isNullOrBlank() || hasSeenClientTag(CLIENT_MSG_TAG_PREFIX + p.clientMessageId)) {
                pendingUserTurn = null
            }
        }

        val hasPendingInteraction = activeStepsMap.any { (stepIdx, step) ->
            val isAskChoice = step.metadata?.tool_call?.name == "ask_question" ||
                    step.generic?.args?.any { it.key == "ask_question" } == true ||
                    step.ask_question != null ||
                    step.requested_interaction?.ask_question != null
            val isWaiting = step.status == CortexStepStatus.CORTEX_STEP_STATUS_WAITING || step.requested_interaction != null ||
                    (isAskChoice && step.status != CortexStepStatus.CORTEX_STEP_STATUS_DONE && step.status != CortexStepStatus.CORTEX_STEP_STATUS_CANCELED && step.status != CortexStepStatus.CORTEX_STEP_STATUS_ERROR)
            isWaiting && !userRespondedStepIndices.contains(stepIdx)
        }
        isWaitingInteraction = hasPendingInteraction

        val artifactUpdate = update.artifact_snapshots_update
        if (artifactUpdate != null && artifactUpdate.artifact_snapshots.isNotEmpty()) {
            val mapped = artifactUpdate.artifact_snapshots.map { snap ->
                ArtifactSnapshot(
                    name = snap.artifact_name,
                    absoluteUri = snap.artifact_absolute_uri,
                    lastEdited = snap.last_edited?.let { "${it.seconds}" } ?: "",
                    summary = snap.artifact_metadata?.summary ?: "",
                    requestFeedback = snap.artifact_metadata?.request_feedback == true,
                    userFacing = snap.artifact_metadata?.user_facing == true
                )
            }
            if (mapped.isNotEmpty()) {
                val current = _artifacts.value.toMutableList()
                mapped.forEach { incoming ->
                    val idx = current.indexOfFirst {
                        (it.absoluteUri.isNotBlank() && it.absoluteUri == incoming.absoluteUri) ||
                        (it.name.isNotBlank() && it.name == incoming.name)
                    }
                    if (idx >= 0) {
                        current[idx] = incoming
                    } else {
                        current.add(incoming)
                    }
                }
                _artifacts.value = current
            }
        }

        val result = getTurns()
        _turns.value = result
        return result
    }

    /**
     * Directly parses an array of Steps (e.g. for offline export or trajectory inspections)
     * and returns the resulting list of ChatMessages.
     */
    fun ingestStepsDirect(steps: List<Step>, convId: String = ""): List<ChatMessage> {
        reset(convId, force = true)
        ingestInitialFullSync(
            indices = steps.indices.toList(),
            steps = steps,
            cascadeRunning = false
        )
        finalizeActiveTurn()
        return toChatMessages(convId)
    }

    /**
     * Parses Chunk 0 (the complete historical trajectory) into completed turns.
     */
    private fun ingestInitialFullSync(indices: List<Int>, steps: List<Step>, cascadeRunning: Boolean) {
        val savedPending = pendingUserTurn
        completedTurns.clear()
        activeStepsMap.clear()
        activeTurnStartStep = 0
        pendingUserTurn = null

        var currentTurnBlocks = mutableListOf<TurnBlock>()
        var currentTurnSteps = mutableListOf<Step>()
        var lastUserStepArrayIndex = -1
        var hasUserInputStep = false

        for (i in steps.indices) {
            val stepIndex = indices.getOrNull(i) ?: i
            val step = steps[i]

            if (step.type == CortexStepType.CORTEX_STEP_TYPE_USER_INPUT || step.user_input != null) {
                hasUserInputStep = true
                if (currentTurnBlocks.isNotEmpty()) {
                    val prevUserStepIdx = if (lastUserStepArrayIndex >= 0) (indices.getOrNull(lastUserStepArrayIndex) ?: lastUserStepArrayIndex) else -1
                    val turnId = "${conversationId}_${prevUserStepIdx + 1}"
                    val tokenUsage = computeTokenUsage(currentTurnSteps)
                    completedTurns.add(ChatTurn.Assistant(turnId = turnId, blocks = currentTurnBlocks.toList(), tokenUsage = tokenUsage, modelId = turnModel(currentTurnSteps)))
                    currentTurnBlocks = mutableListOf()
                    currentTurnSteps = mutableListOf()
                }

                completedTurns.add(userTurnOf(step, stepIndex))
                lastUserStepArrayIndex = i
                activeTurnStartStep = stepIndex + 1
            } else {
                currentTurnSteps.add(step)
                extractStepBlocks(step, stepIndex, isStreaming = false, blocks = currentTurnBlocks)
            }
        }

        if (savedPending != null) {
            val pendingId = savedPending.clientMessageId
            val alreadyInSnapshot = !pendingId.isNullOrBlank() && hasSeenClientTag(CLIENT_MSG_TAG_PREFIX + pendingId)
            if (!hasUserInputStep || (!pendingId.isNullOrBlank() && !alreadyInSnapshot)) {
                pendingUserTurn = savedPending.copy(stepIndex = maxOf(savedPending.stepIndex, steps.size))
            }
        }

        val hasActiveWork = cascadeRunning || currentTurnBlocks.any {
            it is TurnBlock.Permission || (it is TurnBlock.Tool && it.toolCall.status == "PENDING_APPROVAL")
        }
        if (hasActiveWork && currentTurnBlocks.isNotEmpty()) {
            val startIdx = if (lastUserStepArrayIndex >= 0) lastUserStepArrayIndex + 1 else 0
            for (i in startIdx until steps.size) {
                val stepIndex = indices.getOrNull(i) ?: i
                activeStepsMap[stepIndex] = steps[i]
            }
        } else if (currentTurnBlocks.isNotEmpty()) {
            val lastUserStepIdx = if (lastUserStepArrayIndex >= 0) (indices.getOrNull(lastUserStepArrayIndex) ?: lastUserStepArrayIndex) else -1
            val turnId = "${conversationId}_${lastUserStepIdx + 1}"
            val tokenUsage = computeTokenUsage(currentTurnSteps)
            completedTurns.add(ChatTurn.Assistant(turnId = turnId, blocks = currentTurnBlocks.toList(), isStreaming = false, tokenUsage = tokenUsage, modelId = turnModel(currentTurnSteps)))
        }
    }

    /**
     * Ingests live incremental deltas (Chunks 1..N).
     * Touches activeStepsMap; a completed turn only gets the late change of one of its own steps (updateEarlierTurnStep).
     */
    private fun ingestIncrementalDeltas(indices: List<Int>, steps: List<Step>, totalLength: Int) {
        if (totalLength in 1..activeStepsMap.size) {
            activeStepsMap.keys.retainAll { it < totalLength }
        }

        for (i in steps.indices) {
            val stepIndex = indices.getOrNull(i) ?: (activeTurnStartStep + i)
            val step = steps[i]

            if (step.type == CortexStepType.CORTEX_STEP_TYPE_USER_INPUT || step.user_input != null) {
                finalizeActiveTurn()

                val userTurn = userTurnOf(step, stepIndex)
                val pending = pendingUserTurn
                val matchesPending = pending != null && (
                    (!pending.clientMessageId.isNullOrBlank() && pending.clientMessageId == userTurn.clientMessageId) ||
                    (pending.clientMessageId.isNullOrBlank() && !userTurn.viaVoice)
                )
                if (matchesPending) {
                    pendingUserTurn = null
                } else if (pending != null && pending.stepIndex <= stepIndex) {
                    // Another user turn (e.g. a voice_turn) arrived before this pending prompt reached the daemon:
                    // shift the pending stepIndex forward so it never collides with completedTurns.
                    pendingUserTurn = pending.copy(stepIndex = maxOf(stepIndex + 1, totalLength))
                }

                val existingIdx = completedTurns.indexOfFirst { it is ChatTurn.User && it.stepIndex == stepIndex }
                if (existingIdx >= 0) {
                    completedTurns[existingIdx] = userTurn
                } else {
                    completedTurns.add(userTurn)
                }

                activeTurnStartStep = stepIndex + 1
                activeStepsMap.clear()
            } else if (!updateEarlierTurnStep(stepIndex, step)) {
                activeStepsMap[stepIndex] = step
            }
        }
    }

    /**
     * A step of an earlier turn that changed after the next prompt was sent (a tool still running when the reply
     * ended, which finished or failed later) is updated in its own turn. Before, it went into the running turn's steps:
     * the old turn kept showing it running until the chat was loaded again, and its card showed a second time under
     * the newest reply. False (the step belongs to the running turn) when it is not before the running turn's first
     * step, or waits for the user (approvals and questions are handled with the running turn's steps, as before).
     */
    private fun updateEarlierTurnStep(stepIndex: Int, step: Step): Boolean {
        if (stepIndex >= activeTurnStartStep || activeStepsMap.containsKey(stepIndex)) return false
        if (step.status == CortexStepStatus.CORTEX_STEP_STATUS_WAITING || step.requested_interaction != null) return false
        // the reply that shows this step, else the reply after the last prompt before it
        var target = completedTurns.indexOfLast { t -> t is ChatTurn.Assistant && t.blocks.any { it.stepIndex == stepIndex } }
        if (target < 0) {
            var i = completedTurns.indexOfLast { it is ChatTurn.User && it.stepIndex < stepIndex } + 1
            while (i < completedTurns.size) {
                val t = completedTurns[i]
                if (t is ChatTurn.User) break
                if (t is ChatTurn.Assistant) {
                    target = i
                    break
                }
                i++
            }
        }
        if (target < 0) return false
        val turn = completedTurns[target] as ChatTurn.Assistant
        val blocks = mutableListOf<TurnBlock>()
        extractStepBlocks(step, stepIndex, isStreaming = false, blocks = blocks)
        // a step with nothing to show that wasn't shown before: nothing changes
        if (blocks.isEmpty() && turn.blocks.none { it.stepIndex == stepIndex }) return true
        // a new turn object: the message made from the old one is not reused (see messageCache)
        completedTurns[target] = turn.copy(
            blocks = (turn.blocks.filterNot { it.stepIndex == stepIndex } + blocks).sortedBy { it.stepIndex }
        )
        return true
    }

    /** The model that generated a turn: the last step that names one (the enum name, as in AiModel.id). */
    private fun turnModel(steps: Iterable<Step>): String? =
        steps.mapNotNull { stepModel(it) }.lastOrNull()

    /**
     * The model that wrote a step (the enum name, as in AiModel.id). Cloud chats (Remote Agents) always report
     * MODEL_GOOGLE_GEMINI_INTERNAL_BYOM; the real model is in `model_info` ("gemini-4-argon-medium"), mapped back to
     * the listed model, else shown as a readable name ("Gemini 4 Argon (Medium)").
     */
    private fun stepModel(step: Step): String? {
        val meta = step.metadata ?: return null
        val gen = meta.generator_model.name.takeUnless { it.contains("UNSPECIFIED") } ?: return null
        if (gen != "MODEL_GOOGLE_GEMINI_INTERNAL_BYOM") return gen
        val cloudName = meta.model_info?.display_name?.takeIf { it.isNotBlank() } ?: meta.model_info?.model_name?.takeIf { it.isNotBlank() }
            ?: return null
        return ai.antigem.data.remote.services.AgyModelService.modelEnumForCloudName(cloudName) ?: readableModelName(cloudName)
    }

    /** "gemini-3.8-flash-high" → "Gemini 3.8 Flash (High)". */
    private fun readableModelName(slug: String): String {
        val parts = slug.split('-').filter { it.isNotBlank() }
        val levels = setOf("low", "medium", "high", "minimal", "max", "xhigh")
        val level = parts.lastOrNull()?.takeIf { it.lowercase() in levels }
        val words = (if (level != null) parts.dropLast(1) else parts).joinToString(" ") { w -> w.replaceFirstChar { it.uppercaseChar() } }
        return if (level != null) "$words (${level.replaceFirstChar { it.uppercaseChar() }})" else words
    }

    private fun parseTimestampToMillis(ts: Timestamp?): Long? {
        if (ts == null) return null
        return (ts.seconds * 1000L) + (ts.nanos / 1_000_000L)
    }

    private fun parseDurationToMillis(duration: Duration?): Long? {
        if (duration == null) return null
        return (duration.seconds * 1000L) + (duration.nanos / 1_000_000L)
    }

    /**
     * Calculates the aggregated TokenUsage for a set of steps in a turn.
     * Only considers completed PLANNER_RESPONSE steps with valid modelUsage.
     */
    private fun computeTokenUsage(steps: Iterable<Step>): TokenUsage? {
        val allStepsList = steps.toList()
        val plannerSteps = allStepsList.filter {
            it.type == CortexStepType.CORTEX_STEP_TYPE_PLANNER_RESPONSE &&
            it.status == CortexStepStatus.CORTEX_STEP_STATUS_DONE &&
            it.metadata?.model_usage != null
        }

        val startTimes = allStepsList.mapNotNull {
            parseTimestampToMillis(it.metadata?.created_at) ?: parseTimestampToMillis(it.metadata?.started_at)
        }
        val endTimes = allStepsList.mapNotNull {
            parseTimestampToMillis(it.metadata?.completed_at) ?: parseTimestampToMillis(it.metadata?.finished_generating_at)
        }
        val durationMs = if (startTimes.isNotEmpty() && endTimes.isNotEmpty()) {
            val start = startTimes.minOrNull() ?: 0L
            val end = endTimes.maxOrNull() ?: 0L
            if (end >= start) end - start else 0L
        } else 0L

        if (plannerSteps.isEmpty() && durationMs == 0L) return null

        val outputTokens = plannerSteps.sumOf { (it.metadata?.model_usage?.output_tokens ?: 0L).toInt() }
        val promptTokens = (plannerSteps.lastOrNull()?.metadata?.model_usage?.input_tokens ?: 0L).toInt()
        val cachedTokens = plannerSteps.sumOf { (it.metadata?.model_usage?.cache_read_tokens ?: 0L).toInt() }

        if (outputTokens == 0 && promptTokens == 0 && cachedTokens == 0 && durationMs == 0L) return null

        return TokenUsage(
            promptTokens = promptTokens,
            outputTokens = outputTokens,
            cachedTokens = cachedTokens,
            totalTokens = promptTokens + outputTokens,
            durationMs = durationMs,
            reasoningTokens = plannerSteps.sumOf { (it.metadata?.model_usage?.thinking_output_tokens ?: 0L).toInt() },
            // what each model call of the reply used, when it took more than one (a reply that ran tools)
            apiCalls = plannerSteps.takeIf { it.size > 1 }?.mapNotNull { it.metadata?.model_usage }?.map { u ->
                ai.antigem.domain.model.ApiCallUsage(
                    input = u.input_tokens.toInt(),
                    output = u.output_tokens.toInt(),
                    cacheRead = u.cache_read_tokens.toInt(),
                    cacheWrite = u.cache_write_tokens.toInt(),
                    requestId = u.response_id.takeIf { id -> id.isNotBlank() }
                )
            }.orEmpty()
        )
    }

    /**
     * Moves the active turn into the completed turns cache when the turn finishes.
     */
    private fun finalizeActiveTurn() {
        if (activeStepsMap.isEmpty()) return

        val blocks = mutableListOf<TurnBlock>()
        for ((stepIndex, step) in activeStepsMap.toSortedMap()) {
            extractStepBlocks(step, stepIndex, isStreaming = false, blocks = blocks)
        }

        if (blocks.isNotEmpty()) {
            val turnId = "${conversationId}_$activeTurnStartStep"
            val tokenUsage = computeTokenUsage(activeStepsMap.values)
            val existingIndex = completedTurns.indexOfLast { it is ChatTurn.Assistant && it.turnId == turnId }
            if (existingIndex >= 0) {
                val existingTurn = completedTurns[existingIndex] as ChatTurn.Assistant
                val mergedBlocks = (existingTurn.blocks.filterNot { eb -> blocks.any { it.stepIndex == eb.stepIndex } } + blocks)
                    .sortedBy { it.stepIndex }
                completedTurns[existingIndex] = existingTurn.copy(blocks = mergedBlocks, isStreaming = false, tokenUsage = tokenUsage ?: existingTurn.tokenUsage, modelId = turnModel(activeStepsMap.values) ?: existingTurn.modelId)
            } else {
                completedTurns.add(ChatTurn.Assistant(turnId = turnId, blocks = blocks.toList(), isStreaming = false, tokenUsage = tokenUsage, modelId = turnModel(activeStepsMap.values)))
            }
        }

        activeStepsMap.clear()
        isWaitingInteraction = false
    }

    /**
     * Returns the full conversational feed: Completed Turns (cached) + Active Turn (lightweight).
     */
    fun getTurns(): List<ChatTurn> = withTaskResults(buildTurns())

    /** A background task's result (by task id, "task-24"), shown on the command card that started the task too. */
    private val taskResults = java.util.concurrent.ConcurrentHashMap<String, String>()
    @Volatile private var taskResultsVersion = 0
    @Volatile private var taskPatchedTurns = java.util.IdentityHashMap<ChatTurn, Pair<Int, ChatTurn>>()

    /** The turns with each background task's result added to the card of the command that started it. */
    private fun withTaskResults(turns: List<ChatTurn>): List<ChatTurn> {
        if (taskResults.isEmpty()) return turns
        val version = taskResultsVersion
        val known = taskPatchedTurns
        val next = java.util.IdentityHashMap<ChatTurn, Pair<Int, ChatTurn>>()
        val out = turns.map { t ->
            val turn = t as? ChatTurn.Assistant ?: return@map t
            val patched = known[t]?.takeIf { it.first == version }?.second ?: patchTaskCards(turn)
            next[t] = version to patched
            patched
        }
        taskPatchedTurns = next
        return out
    }

    private fun patchTaskCards(turn: ChatTurn.Assistant): ChatTurn {
        var changed = false
        val blocks = turn.blocks.map { b ->
            val tool = (b as? TurnBlock.Tool)?.toolCall ?: return@map b
            // a subagent card: its subagent's reply
            if (tool.name == "subagent" && tool.linkedConversationId != null) {
                val reply = taskResults["chat:" + tool.linkedConversationId] ?: return@map b
                changed = true
                return@map (b as TurnBlock.Tool).copy(toolCall = tool.copy(output = tool.output + "\n\n" + L.chat.trajectoryEngine.subagentReplyHeader + "\n" + reply))
            }
            if (tool.toolType != ToolType.BASH) return@map b
            // the "moved to the background" note is the card's first line (see extractToolCallFromStep): only the start
            // of the output is read, and the task's result is looked up by its id (a long chat has many shell cards,
            // and every one is checked again when a task result comes in)
            val head = tool.output.take(200).substringBefore('\n')
            val taskId = TASK_ID.find(head)?.value ?: return@map b
            if (head != L.chat.trajectoryEngine.movedToBackground(taskId)) return@map b
            val result = taskResults[taskId] ?: return@map b
            changed = true
            (b as TurnBlock.Tool).copy(toolCall = tool.copy(
                output = tool.output + "\n\n" + L.chat.trajectoryEngine.backgroundTaskResult + "\n" + result,
                exitCode = tool.exitCode ?: GENERIC_EXIT_CODE.find(result.take(300))?.groupValues?.get(1)?.toIntOrNull()
            ))
        }
        return if (changed) turn.copy(blocks = blocks) else turn
    }

    private fun buildTurns(): List<ChatTurn> {
        val pending = pendingUserTurn
        val showPending = pending != null && completedTurns.none { it is ChatTurn.User && it.stepIndex == pending.stepIndex }
        // If another turn (e.g. a voice_turn or active response) is already running ahead of a waiting typed prompt,
        // attach activeTurn to completedTurns first and keep pendingUserTurn at the tail.
        val pendingAfterActive = showPending &&
            activeTurnStartStep <= pending!!.stepIndex &&
            (activeStepsMap.isNotEmpty() || (isRunning && completedTurns.lastOrNull() is ChatTurn.User))
        val baseTurns = if (showPending && !pendingAfterActive) {
            completedTurns + pending!!
        } else {
            completedTurns.toList()
        }

        val nextAssistantStartStep = if (showPending && !pendingAfterActive) activeTurnStartStep + 1 else activeTurnStartStep
        val turnId = "${conversationId}_$nextAssistantStartStep"
        val existingAssistantIdx = baseTurns.indexOfLast { it is ChatTurn.Assistant && it.turnId == turnId }

        if (activeStepsMap.isEmpty()) {
            val activeList = if ((isRunning || showPending) && !isWaitingInteraction) {
                if (existingAssistantIdx >= 0) {
                    val existingTurn = baseTurns[existingAssistantIdx] as ChatTurn.Assistant
                    val updatedTurn = existingTurn.copy(isStreaming = true)
                    baseTurns.toMutableList().apply { set(existingAssistantIdx, updatedTurn) }
                } else {
                    val activeTurn = ChatTurn.Assistant(
                        turnId = turnId,
                        blocks = emptyList(),
                        isStreaming = true
                    )
                    baseTurns + activeTurn
                }
            } else {
                baseTurns
            }
            return if (pendingAfterActive) activeList + pending!! else activeList
        }

        val activeBlocks = mutableListOf<TurnBlock>()
        var waitingFound = false
        val lastBlocks = stepBlocksCache
        val nextBlocks = java.util.IdentityHashMap<Step, StepBlocks>(activeStepsMap.size * 2)

        for ((stepIndex, step) in activeStepsMap.toSortedMap()) {
            val isStepRunning = step.status == CortexStepStatus.CORTEX_STEP_STATUS_RUNNING ||
                    step.status == CortexStepStatus.CORTEX_STEP_STATUS_PENDING ||
                    step.status == CortexStepStatus.CORTEX_STEP_STATUS_GENERATING ||
                    step.status == CortexStepStatus.CORTEX_STEP_STATUS_QUEUED

            val isAskChoice = step.metadata?.tool_call?.name == "ask_question" ||
                    step.generic?.args?.any { it.key == "ask_question" } == true ||
                    step.ask_question != null ||
                    step.requested_interaction?.ask_question != null
            val isWaiting = step.status == CortexStepStatus.CORTEX_STEP_STATUS_WAITING || step.requested_interaction != null ||
                    (isAskChoice && step.status != CortexStepStatus.CORTEX_STEP_STATUS_DONE && step.status != CortexStepStatus.CORTEX_STEP_STATUS_CANCELED && step.status != CortexStepStatus.CORTEX_STEP_STATUS_ERROR)

            if (isWaiting && !userRespondedStepIndices.contains(stepIndex)) {
                waitingFound = true
            }

            val streaming = isStepRunning && isRunning
            val responded = userRespondedStepIndices.contains(stepIndex)
            val detail = detailState(stepIndex)
            val known = lastBlocks[step]
            val entry = if (known != null && known.stepIndex == stepIndex && known.streaming == streaming &&
                known.responded == responded && known.trajectoryId == trajectoryId && known.detail == detail) {
                known
            } else {
                val blocks = mutableListOf<TurnBlock>()
                extractStepBlocks(step, stepIndex, isStreaming = streaming, blocks = blocks)
                StepBlocks(stepIndex, streaming, responded, trajectoryId, detail, blocks)
            }
            nextBlocks[step] = entry
            activeBlocks.addAll(entry.blocks)
        }
        stepBlocksCache = nextBlocks

        isWaitingInteraction = waitingFound

        val finalBlocks = if (existingAssistantIdx >= 0) {
            val existingTurn = baseTurns[existingAssistantIdx] as ChatTurn.Assistant
            (existingTurn.blocks.filterNot { eb -> activeBlocks.any { it.stepIndex == eb.stepIndex } } + activeBlocks)
                .sortedBy { it.stepIndex }
        } else {
            activeBlocks.toList()
        }

        val activeTokenUsage = computeTokenUsage(activeStepsMap.values)
        val turns = if (finalBlocks.isNotEmpty() || (isRunning && !isWaitingInteraction)) {
            val activeTurn = ChatTurn.Assistant(
                turnId = turnId,
                blocks = finalBlocks,
                isStreaming = isRunning && !isWaitingInteraction,
                tokenUsage = activeTokenUsage,
                modelId = turnModel(activeStepsMap.values)
            )
            if (existingAssistantIdx >= 0) {
                baseTurns.toMutableList().apply {
                    set(existingAssistantIdx, activeTurn)
                }
            } else {
                baseTurns + activeTurn
            }
        } else {
            baseTurns
        }
        return if (pendingAfterActive) turns + pending!! else turns
    }

    /**
     * Converts current turns to [ChatMessage]s for UI consumption.
     */
    fun toChatMessages(convId: String = conversationId): List<ChatMessage> {
        val currentTurns = getTurns()
        val messages = mutableListOf<ChatMessage>()
        val seenMsgIds = mutableSetOf<String>()
        val lastMessages = messageCache
        val nextMessages = java.util.IdentityHashMap<ChatTurn, ChatMessage>(currentTurns.size * 2)

        for (turn in currentTurns) {
            when (turn) {
                is ChatTurn.User -> {
                    val uId = "user_${convId}_${turn.stepIndex}"
                    if (seenMsgIds.contains(uId)) {
                        continue
                    }
                    seenMsgIds.add(uId)
                    val known = lastMessages[turn]
                    val msg = if (known != null && known.id == uId && known.conversationId == convId) known else ChatMessage(
                        id = uId,
                        conversationId = convId,
                        role = MessageRole.USER,
                        content = turn.text,
                        attachments = turn.attachments,
                        stepIndex = turn.stepIndex,
                        createdAt = turn.createdAt ?: firstSeenAt.getOrPut(turn.stepIndex) { System.currentTimeMillis() },
                        rawContent = turn.rawText,
                        viaVoice = turn.viaVoice,
                        voiceLine = turn.voiceLine,
                        checkpointKey = turn.clientMessageId
                    )
                    nextMessages[turn] = msg
                    messages.add(msg)
                }
                is ChatTurn.Assistant -> {
                    var aId = turn.turnId.ifBlank { "asst_${convId}_$activeTurnStartStep" }
                    var counter = 1
                    while (seenMsgIds.contains(aId)) {
                        aId = "${turn.turnId}_$counter"
                        counter++
                    }
                    seenMsgIds.add(aId)
                    // Antigravity compacted the chat in this turn: each checkpoint is a summary row where it happened,
                    // between the parts of the reply before and after it
                    if (turn.blocks.any { it is TurnBlock.Checkpoint }) {
                        var part = mutableListOf<TurnBlock>()
                        var partId = aId
                        val lastIndex = turn.blocks.lastIndex
                        turn.blocks.forEachIndexed { i, block ->
                            if (block is TurnBlock.Checkpoint) {
                                if (part.isNotEmpty()) messages.add(assistantMessage(convId, partId, turn, part, streaming = false, withUsage = false))
                                part = mutableListOf()
                                messages.add(checkpointMessage(convId, block))
                                partId = "${aId}_after_${block.stepIndex}"
                            } else {
                                part.add(block)
                            }
                            if (i == lastIndex && part.isNotEmpty()) {
                                messages.add(assistantMessage(convId, partId, turn, part, streaming = turn.isStreaming, withUsage = true))
                            }
                        }
                        continue
                    }
                    // a finished turn's message is made once; one with an approval card follows the user's answer
                    val cacheable = turn.blocks.none { it is TurnBlock.Permission }
                    val usageModel = turn.modelId?.let { modelDisplayName(it) }
                    val known = if (cacheable) lastMessages[turn] else null
                    if (known != null && known.id == aId && known.conversationId == convId &&
                        (turn.tokenUsage == null || usageModel == null || known.tokenUsage?.model == usageModel)) {
                        nextMessages[turn] = known
                        messages.add(known)
                        continue
                    }
                    val msg = assistantMessage(convId, aId, turn, turn.blocks, streaming = turn.isStreaming, withUsage = true)
                    if (cacheable) nextMessages[turn] = msg
                    messages.add(msg)
                }
            }
        }
        messageCache = nextMessages
        return messages
    }

    /**
     * A reply's message from [blocks] (thinking, text, tools, approvals, errors, notices), in their order. [withUsage]:
     * this part carries the turn's token usage (a turn split by a checkpoint has it on its last part only).
     */
    private fun assistantMessage(
        convId: String,
        id: String,
        turn: ChatTurn.Assistant,
        blocks: List<TurnBlock>,
        streaming: Boolean,
        withUsage: Boolean
    ): ChatMessage {
        val usageModel = turn.modelId?.let { modelDisplayName(it) }
        val thoughts = mutableListOf<String>()
        var maxDuration: Long? = null
        val toolCalls = mutableListOf<ToolCall>()
        val contentParts = mutableListOf<String>()

        for (block in blocks) {
            when (block) {
                is TurnBlock.Thinking -> {
                    val thoughtText = block.thought.trim()
                    val streamTag = if (block.isStreaming) ":streaming" else ""
                    val durTag = if (block.durationMs != null && block.durationMs > 0) ":${block.durationMs}" else ""
                    if (thoughtText.isNotBlank()) {
                        contentParts.add("<!-- thought$streamTag$durTag -->\n$thoughtText\n<!-- /thought -->")
                        thoughts.add(thoughtText)
                    }
                    if (block.durationMs != null && block.durationMs > 0) {
                        maxDuration = maxOf(maxDuration ?: 0L, block.durationMs)
                    }
                }
                is TurnBlock.Text -> {
                    if (block.markdown.isNotBlank()) {
                        contentParts.add(block.markdown.trim())
                    }
                }
                is TurnBlock.Tool -> {
                    if (toolCalls.none { it.stepIndex == block.stepIndex }) {
                        toolCalls.add(block.toolCall)
                        contentParts.add("<!-- tool_call:${block.toolCall.id} -->")
                    }
                }
                is TurnBlock.Permission -> {
                    if (toolCalls.none { it.stepIndex == block.stepIndex }) {
                        val permCmd = block.interaction.permission?.resource?.target?.takeIf { it.isNotBlank() }
                            ?: block.interaction.permission?.actionDescription?.takeIf { it.isNotBlank() }
                            ?: L.chat.trajectoryEngine.permissionRequired
                        val permTool = ToolCall(
                            id = block.stepIndex.toString(),
                            name = block.interaction.permission?.resource?.action ?: "permission",
                            toolType = ToolType.BASH,
                            command = permCmd,
                            status = if (userRespondedStepIndices.contains(block.stepIndex)) "RUNNING" else "PENDING_APPROVAL",
                            stepIndex = block.stepIndex,
                            trajectoryId = block.trajectoryId
                        )
                        toolCalls.add(permTool)
                        contentParts.add("<!-- tool_call:${permTool.id} -->")
                    }
                }
                is TurnBlock.ErrorNotice -> {
                    // escaped JSON on one line: a quote or line break in the message no longer breaks the
                    // card (it then showed the whole raw payload as the message)
                    val errJson = buildJsonObject {
                        put("title", block.title)
                        put("userMessage", block.userMessage)
                        put("shortError", block.shortError)
                        put("fullError", block.fullError)
                        if (block.errorCode != null) put("errorCode", block.errorCode)
                        if (block.errorId.isNotBlank()) put("errorId", block.errorId)
                    }.toString()
                    contentParts.add("<!-- error:${block.stepIndex} -->\n$errJson\n<!-- /error -->")
                }
                // shown as its own summary row (see toChatMessages)
                is TurnBlock.Checkpoint -> {}
                is TurnBlock.SystemNotice -> {
                    if (block.content.isNotBlank()) {
                        val noticeToolId = "notice_${block.stepIndex}"
                        if (toolCalls.none { it.id == noticeToolId || it.stepIndex == block.stepIndex }) {
                            val noticeTool = ToolCall(
                                id = noticeToolId,
                                name = "system_notice",
                                toolType = ToolType.SYSTEM_NOTIFICATION,
                                command = block.title.ifBlank { L.chat.trajectoryEngine.systemNotification },
                                status = "SUCCESS",
                                output = block.content,
                                // a notice is no command: no "exit 0" badge
                                exitCode = null,
                                stepIndex = block.stepIndex,
                                linkedConversationId = block.linkedConversationId
                            )
                            toolCalls.add(noticeTool)
                            contentParts.add("<!-- tool_call:$noticeToolId -->")
                        }
                    }
                }
            }
        }

        val combinedContent = contentParts.joinToString("\n\n").trim()
        val combinedThought = thoughts.joinToString("\n\n").trim().takeIf { it.isNotBlank() }

        val msg = (
            ChatMessage(
                id = id,
                conversationId = convId,
                role = MessageRole.ASSISTANT,
                content = combinedContent,
                thoughtText = combinedThought,
                thoughtDurationMs = maxDuration,
                toolCalls = toolCalls,
                isStreaming = streaming,
                tokenUsage = if (!withUsage) null else turn.tokenUsage?.let { u -> usageModel?.let { u.copy(model = it) } ?: u },
                modelId = turn.modelId
            )
        )
        return msg
    }

    /**
     * A checkpoint step as a block; null for an intent-only one. Data the live stream left out (all of it, until
     * applyCheckpointDetails) gives number 0: the row then shows no caption rather than a guessed one.
     */
    private fun checkpointBlock(stepIndex: Int, c: exa.language_server_pb.CortexStepCheckpoint, createdAt: Long?): TurnBlock.Checkpoint? {
        if (c.intent_only) return null
        val summary = c.session_summary.trim().removePrefix("<summary>").removeSuffix("</summary>").trim()
            .ifBlank { c.user_intent.trim() }
        val loaded = summary.isNotEmpty() || c.included_step_index_end > 0 || c.checkpoint_index > 0
        val count = c.included_step_index_end - c.included_step_index_start
        return TurnBlock.Checkpoint(
            stepIndex = stepIndex,
            number = if (loaded) c.checkpoint_index + 1 else 0,
            stepCount = if (loaded) count.coerceAtLeast(0) else 0,
            summary = summary,
            fallback = c.model_summarization_failed || c.used_fallback_summary,
            createdAt = createdAt
        )
    }

    /** An Antigravity checkpoint as the chat's summary row: the summary, and "#2 · 5 steps summarized" as its caption. */
    private fun checkpointMessage(convId: String, c: TurnBlock.Checkpoint): ChatMessage {
        val caption = if (c.number <= 0) null else buildString {
            append("#").append(c.number)
            if (c.stepCount > 0) append(" · ").append(L.chat.trajectoryEngine.countStepsSummarized(c.stepCount))
            if (c.fallback) append(" · ").append(L.chat.trajectoryEngine.fallbackSummaryTheModelsSummaryFailed)
        }
        return ChatMessage(
            id = "checkpoint_${convId}_${c.stepIndex}",
            conversationId = convId,
            role = MessageRole.SUMMARY,
            content = c.summary,
            contextSummary = c.summary,
            stepIndex = c.stepIndex,
            createdAt = c.createdAt ?: firstSeenAt.getOrPut(c.stepIndex) { System.currentTimeMillis() },
            // the summary card's caption (Antigravity checkpoints only)
            rawContent = caption
        )
    }

    /**
     * Extracts blocks strictly in-order from a single Step protobuf message.
     */
    private fun extractStepBlocks(
        streamStep: Step,
        stepIndex: Int,
        isStreaming: Boolean,
        blocks: MutableList<TurnBlock>
    ) {
        // the full copy of a step the stream sent without its detail, once its card was opened (see applyFullStep)
        val full = fullSteps[stepIndex]
        val step = when {
            full == null || full === streamStep -> full ?: streamStep
            stepKey(full) == stepKey(streamStep) -> full
            else -> {
                // another step is at this index now (a revert, a run again): the old full copy is not about it
                fullSteps.remove(stepIndex)
                fullStepsAsked.remove(stepIndex)
                streamStep
            }
        }
        if (step !== streamStep || !isSlimStep(streamStep)) {
            extractStepBlocksOf(step, stepIndex, isStreaming, blocks)
            return
        }
        // without its detail: its cards say so, and opening one reads the step (nothing is read before that)
        val key = stepKey(streamStep)
        if (slimStepKeys.put(stepIndex, key).let { it != null && it != key }) fullStepsAsked.remove(stepIndex)
        if (noDetailSteps[stepIndex] == key) {
            // its full copy had nothing more: the card shows what there is
            extractStepBlocksOf(streamStep, stepIndex, isStreaming, blocks)
            return
        }
        val from = blocks.size
        extractStepBlocksOf(streamStep, stepIndex, isStreaming, blocks)
        for (i in from until blocks.size) {
            val b = blocks[i]
            if (b is TurnBlock.Tool) blocks[i] = b.copy(toolCall = b.toolCall.copy(detailPending = true))
        }
    }

    private fun extractStepBlocksOf(
        step: Step,
        stepIndex: Int,
        isStreaming: Boolean,
        blocks: MutableList<TurnBlock>
    ) {
        if (step.type == CortexStepType.CORTEX_STEP_TYPE_USER_INPUT || step.user_input != null) {
            return
        }

        // a compaction (`/compact`, or Antigravity's own when the context fills): its summary replaced the steps before
        // it. Intent-only checkpoints just note what the user wants and replace nothing, so they are not shown.
        if (step.type == CortexStepType.CORTEX_STEP_TYPE_CHECKPOINT || step.checkpoint != null) {
            val c = checkpointDetails[stepIndex] ?: step.checkpoint ?: exa.language_server_pb.CortexStepCheckpoint()
            checkpointBlock(stepIndex, c, parseTimestampToMillis(step.metadata?.created_at)?.takeIf { it > 0 })?.let { blocks.add(it) }
            return
        }

        if (step.type == CortexStepType.CORTEX_STEP_TYPE_PLANNER_RESPONSE || step.planner_response != null) {
            val thinking = step.planner_response?.thinking
            val response = step.planner_response?.response
            val thinkingDurationMs = parseDurationToMillis(step.planner_response?.thinking_duration)

            if (!thinking.isNullOrBlank()) {
                blocks.add(TurnBlock.Thinking(stepIndex = stepIndex, thought = thinking, durationMs = thinkingDurationMs, isStreaming = isStreaming))
            }
            if (!response.isNullOrBlank()) {
                blocks.add(TurnBlock.Text(stepIndex = stepIndex, markdown = response, isStreaming = isStreaming))
            }
            return
        }

        if (step.type == CortexStepType.CORTEX_STEP_TYPE_SYSTEM_MESSAGE || step.system_message != null) {
            val sysMsg = step.system_message
            val agentMsg = sysMsg?.agent_message
            val rawText = sysMsg?.message?.takeIf { it.isNotBlank() } ?: agentMsg?.content?.takeIf { it.isNotBlank() } ?: ""
            // the hub starts an agent message with "[Message] timestamp=… sender=…": the card's title says who sent it
            val msgText = rawText.replace(MESSAGE_HEADER, "").trim()
            // who sent it: a background task ("task-3") or another chat (a subagent's reply)
            val sender = agentMsg?.sender?.takeIf { it.isNotBlank() }
            val source = agentMsg?.source_metadata
            val otherChat = (source?.conversation_id?.takeIf { it.isNotBlank() } ?: source?.tool?.conversation_id)
                ?.takeIf { it.isNotBlank() && it != conversationId && it != trajectoryId }
            val renderTitle = sysMsg?.render_info?.title?.takeIf { it.isNotBlank() && it != "System" }
                ?: agentMsg?.render_details?.message_title?.takeIf { it.isNotBlank() }
                ?: sender?.let { TASK_ID.find(it)?.value }?.let { L.chat.trajectoryEngine.taskResult(it) }
                ?: otherChat?.let { L.chat.trajectoryEngine.subagentReply }
                ?: agentMsg?.source_metadata?.tool?.title?.takeIf { it.isNotBlank() }
                ?: extractTitleFromSystemMessage(rawText)
            val isHidden = sysMsg?.render_info?.hidden == true || sysMsg?.agent_message?.hide_from_user == true

            val isBackgroundStopNotice = msgText.contains("subagents and background tasks have been stopped", ignoreCase = true) ||
                    msgText.contains("server restart", ignoreCase = true) ||
                    msgText.contains("stopped due to server restart", ignoreCase = true)
            // a subagent's reply: also shown on the subagent card that started it
            if (otherChat != null && !isBackgroundStopNotice && msgText.isNotBlank()) {
                if (taskResults.put("chat:$otherChat", msgText) != msgText) taskResultsVersion++
            }
            // a background task's result: also shown on the card of the command that started it
            if (!isBackgroundStopNotice && msgText.isNotBlank()) {
                sender?.let { TASK_ID.find(it)?.value }?.let { id ->
                    if (taskResults.put(id, msgText) != msgText) taskResultsVersion++
                }
            }

            if (!isHidden && !isBackgroundStopNotice && msgText.isNotBlank()) {
                blocks.add(
                    TurnBlock.SystemNotice(
                        stepIndex = stepIndex,
                        title = renderTitle,
                        content = msgText,
                        linkedConversationId = otherChat
                    )
                )
            }
            return
        }

        val stepError = step.error_message?.error.realError() ?: step.error.realError()
        val isErrorType = step.type == CortexStepType.CORTEX_STEP_TYPE_ERROR_MESSAGE ||
                step.status == CortexStepStatus.CORTEX_STEP_STATUS_ERROR ||
                stepError != null

        if (isErrorType) {
            val userMsg = stepError?.user_error_message?.takeIf { it.isNotBlank() } ?: L.chat.trajectoryEngine.agentExecutionError
            val shortErr = stepError?.short_error?.takeIf { it.isNotBlank() }
                ?: stepError?.model_error_message?.takeIf { it.isNotBlank() }
                ?: ""
            val fullErr = stepError?.full_error?.takeIf { it.isNotBlank() } ?: ""
            val code = stepError?.error_code
            val errId = stepError?.error_id ?: ""

            val cancelled = shortErr.contains("cancel", ignoreCase = true) ||
                userMsg.contains("cancel", ignoreCase = true) || userMsg.contains("stopped by user", ignoreCase = true)
            // a problem of the agent itself (sign-in, quota, model, network), not of what the tool did
            val agentTitle = when {
                cancelled -> null
                shortErr.contains("auth", ignoreCase = true) || userMsg.contains("auth", ignoreCase = true) -> L.chat.trajectoryEngine.authenticationRequired
                shortErr.contains("quota", ignoreCase = true) || shortErr.contains("credit", ignoreCase = true) || code == 429 -> L.chat.trajectoryEngine.quotaUsageLimitExceeded
                shortErr.contains("model not found", ignoreCase = true) || shortErr.contains("unknown model", ignoreCase = true) -> L.chat.trajectoryEngine.modelConfigurationError
                shortErr.contains("network", ignoreCase = true) || shortErr.contains("connect", ignoreCase = true) -> L.chat.trajectoryEngine.networkServerConnectionError
                else -> null
            }

            // a tool that failed: keep its card (command, output, exit code) and add the error to it, instead of
            // replacing the whole card with a generic error notice. When the agent itself hit a problem while the tool
            // ran (sign-in, quota…), the card only says it failed and the notice below it says why, as before.
            if (step.type != CortexStepType.CORTEX_STEP_TYPE_ERROR_MESSAGE && isToolStep(step)) {
                // the card of its kind when it has one (a failed edit_file names its file, not "code_action")
                val failed = (specialStepBlock(step, stepIndex) as? TurnBlock.Tool)?.toolCall ?: extractToolCallFromStep(step, stepIndex)
                if (failed != null) {
                    val errText = if (agentTitle != null) "" else listOf(stepError?.user_error_message.orEmpty(), shortErr, fullErr)
                        .map { it.trim() }.filter { it.isNotBlank() }.distinct().joinToString("\n")
                    blocks.add(
                        TurnBlock.Tool(
                            stepIndex = stepIndex,
                            toolCall = failed.copy(
                                status = if (cancelled) "TERMINATED" else "FAILED",
                                output = listOf(failed.output, errText).filter { it.isNotBlank() }.joinToString("\n\n")
                            )
                        )
                    )
                    if (agentTitle == null) return
                }
            }

            val title = when {
                cancelled -> L.chat.trajectoryEngine.generationStoppedByUser
                else -> agentTitle ?: L.chat.trajectoryEngine.agentExecutionError
            }

            blocks.add(
                TurnBlock.ErrorNotice(
                    stepIndex = stepIndex,
                    title = title,
                    userMessage = userMsg,
                    shortError = shortErr,
                    fullError = fullErr,
                    errorCode = code,
                    errorId = errId,
                    rawJson = if (fullErr.isBlank() && stepError != null) stepError.toString() else ""
                )
            )
            return
        }

        // steps the agent keeps for itself (no card), and steps that are not tools at all (a row, or their own card)
        if (isInternalStep(step)) return
        specialStepBlock(step, stepIndex)?.let {
            blocks.add(it)
            return
        }

        val toolCall = extractToolCallFromStep(step, stepIndex)
        if (toolCall != null) {
            blocks.add(TurnBlock.Tool(stepIndex = stepIndex, toolCall = toolCall))
        }
    }

    /** Bookkeeping steps of the agent: never a card ("Ran unknown tool" before). */
    private fun isInternalStep(step: Step): Boolean =
        step.type in INTERNAL_STEP_TYPES || step.ephemeral_message != null || step.finish != null ||
            step.suggested_responses != null || step.plan_input != null ||
            step.generic?.result?.step_render_info?.hidden == true

    /** The hub's own title of a step: "Killed task · Start background HTTP server on port 8123". */
    private fun renderTitle(info: exa.language_server_pb.StepRenderInfo?): String? {
        info ?: return null
        val parts = info.title_parts.mapNotNull { p -> p.text.takeIf { it.isNotBlank() } }
        val title = info.title.takeIf { it.isNotBlank() } ?: parts.joinToString(" ").takeIf { it.isNotBlank() }
        return listOfNotNull(info.title_prefix.takeIf { it.isNotBlank() }, title).joinToString(" · ").takeIf { it.isNotBlank() }
    }

    private fun fileName(uri: String): String = uri.removePrefix("file://").let { p -> p.substringAfterLast('/').ifBlank { p } }

    /**
     * Steps that are not plain tools: a task boundary, a notice to the user, a wait or a code review answer become a
     * System row; terminal, file-view, file-change and subagent steps get the card of their kind. Null: a normal tool.
     */
    private fun specialStepBlock(step: Step, stepIndex: Int): TurnBlock? {
        fun notice(title: String, content: String) =
            TurnBlock.SystemNotice(stepIndex = stepIndex, title = title, content = content.ifBlank { title })
        step.task_boundary?.let { t ->
            val body = listOf(t.task_status, t.task_summary.ifBlank { t.delta_summary }).filter { it.isNotBlank() }.joinToString("\n\n")
            return notice(L.chat.trajectoryEngine.taskBoundary(t.task_name.ifBlank { "…" }), body)
        }
        step.notify_user?.let { n ->
            val files = n.review_absolute_uris.joinToString("\n") { "• " + fileName(it) }
            return notice(L.chat.trajectoryEngine.agentNotice, listOf(n.notification_content, files).filter { it.isNotBlank() }.joinToString("\n\n"))
        }
        step.wait?.let { w ->
            return notice(L.chat.trajectoryEngine.waited(formatWait(w.duration_ms)), "")
        }
        step.code_acknowledgement?.let { c ->
            val title = if (c.is_accept) L.chat.trajectoryEngine.changesAccepted else L.chat.trajectoryEngine.changesRejected
            return notice(title, c.written_feedback)
        }
        // the rest are tool cards: the base card (status, time, pictures) with their own command and output. A plain tool
        // step has none of these fields: it returns here, before its card is made (the caller makes it once)
        val ownCard = step.command_status != null || step.send_command_input != null || step.read_terminal != null ||
            step.view_file_outline != null || step.view_code_item != null || step.view_content_chunk != null ||
            (step.code_action != null && step.metadata?.tool_call?.name.orEmpty() !in CODE_ACTION_TOOLS_WITH_CARDS) ||
            step.file_change != null || step.invoke_subagent != null || step.browser_subagent != null
        if (!ownCard) return null
        val base = extractToolCallFromStep(step, stepIndex) ?: return null
        fun card(name: String, type: ToolType, command: String, output: String, exitCode: Int? = null,
                 createdFile: Boolean = false, linked: String? = null) =
            TurnBlock.Tool(stepIndex = stepIndex, toolCall = base.copy(
                name = name, toolType = type, command = command.ifBlank { name }, output = output,
                exitCode = exitCode, createdFile = createdFile, linkedConversationId = linked
            ))
        step.command_status?.let { c ->
            val out = c.combined.ifBlank { listOf(c.stdout, c.stderr).filter { it.isNotBlank() }.joinToString("\n") }
            val done = c.status == CortexStepStatus.CORTEX_STEP_STATUS_DONE
            return card("command_status", ToolType.BASH, L.chat.trajectoryEngine.commandStatus(c.command_id), out, if (done) c.exit_code else null)
        }
        step.send_command_input?.let { c ->
            val cmd = if (c.terminate) L.chat.trajectoryEngine.terminateCommand(c.command_id) else c.input.trim()
            val out = c.output?.let { o -> o.full.ifBlank { o.truncated } }.orEmpty()
            return card("send_command_input", ToolType.BASH, cmd, out, if (!c.running && out.isNotBlank()) c.exit_code else null)
        }
        step.read_terminal?.let { t ->
            return card("read_terminal", ToolType.BASH, t.name.ifBlank { t.process_id }, t.contents)
        }
        step.view_file_outline?.let { v ->
            val out = v.outline_items.joinToString("\n").ifBlank { v.contents }
            return card("view_file_outline", ToolType.VIEW_FILE, L.chat.trajectoryEngine.fileOutline(fileName(v.absolute_path_uri)), out)
        }
        step.view_code_item?.let { v ->
            return card("view_code_item", ToolType.VIEW_FILE, fileName(v.absolute_uri) + v.node_paths.takeIf { it.isNotEmpty() }?.joinToString(", ", " · ").orEmpty(), base.output)
        }
        step.view_content_chunk?.let { v ->
            return card("view_content_chunk", ToolType.VIEW_FILE, v.document_id + " #" + v.position, base.output)
        }
        // the CLI's write_file / edit_file (and other code actions without a card of their own): the file and its diff
        step.code_action?.let { c ->
            val name = step.metadata?.tool_call?.name.orEmpty()
            if (name !in CODE_ACTION_TOOLS_WITH_CARDS) {
                val uri = c.action_spec?.create_file?.path?.absolute_uri?.takeIf { it.isNotBlank() }
                    ?: c.action_spec?.command?.file_?.absolute_uri?.takeIf { it.isNotBlank() }
                    ?: c.action_result?.edit?.absolute_uri?.takeIf { it.isNotBlank() }
                    ?: step.metadata?.tool_call?.arguments_json?.let { ARG_PATH.find(it)?.groupValues?.get(1) }
                    ?: ""
                val diff = signedDiff(c.action_result?.edit?.diff?.unified_diff)
                // a new file: made by create_file, and nothing of an old one removed (an overwrite shows the old lines go)
                val created = c.action_spec?.create_file != null && diff?.lines()?.none { it.startsWith("-") } != false
                return card(name.ifBlank { "code_action" }, ToolType.EDIT_FILE, fileName(uri),
                    diff ?: c.description.ifBlank { c.code_instruction }, createdFile = created)
            }
        }
        step.file_change?.let { f ->
            val created = f.file_change_type == exa.language_server_pb.FileChangeType.FILE_CHANGE_TYPE_CREATE
            return card("file_change", ToolType.EDIT_FILE, fileName(f.absolute_path_uri), signedDiff(f.diff?.unified_diff) ?: f.instruction, createdFile = created)
        }
        step.invoke_subagent?.let { a ->
            val spec = a.subagents.firstOrNull()
            val who = listOfNotNull(spec?.role, spec?.type_name, a.subagent_name).firstOrNull { it.isNotBlank() }.orEmpty()
            val prompt = a.prompt.ifBlank { spec?.initial_prompt.orEmpty() }
            val linked = a.results.firstNotNullOfOrNull { it.conversation_id.takeIf { id -> id.isNotBlank() } } ?: a.conversation_id.takeIf { it.isNotBlank() }
            return card("subagent", ToolType.UNKNOWN, who, prompt.ifBlank { base.output }, linked = linked)
        }
        step.browser_subagent?.let { b ->
            val out = listOf(b.result, b.task_summary).filter { it.isNotBlank() }.joinToString("\n\n").ifBlank { b.task }
            return card("browser_subagent", ToolType.UNKNOWN, b.task_name.ifBlank { b.task.take(80) }, out)
        }
        return null
    }

    private fun formatWait(ms: Long): String = when {
        ms >= 60_000 -> "${ms / 60_000}m ${(ms % 60_000) / 1000}s"
        ms >= 1000 -> "${ms / 1000}s"
        else -> "${ms}ms"
    }

    /**
     * A diff of the hub as the edit cards show it: each line with its "+" / "-" / " " mark. The hub keeps the kind of a
     * line apart from its text; when every text already starts with its mark it is used as it is.
     */
    private fun signedDiff(diff: exa.language_server_pb.UnifiedDiff?): String? {
        val lines = diff?.lines?.takeIf { it.isNotEmpty() } ?: return null
        fun mark(t: exa.language_server_pb.UnifiedDiffLineType) = when (t) {
            exa.language_server_pb.UnifiedDiffLineType.UNIFIED_DIFF_LINE_TYPE_INSERT -> "+"
            exa.language_server_pb.UnifiedDiffLineType.UNIFIED_DIFF_LINE_TYPE_DELETE -> "-"
            exa.language_server_pb.UnifiedDiffLineType.UNIFIED_DIFF_LINE_TYPE_UNCHANGED -> " "
            else -> null
        }
        val typed = lines.filter { mark(it.type) != null }
        val alreadyMarked = typed.isNotEmpty() && typed.all { it.text.startsWith(mark(it.type)!!) }
        return lines.joinToString("\n") { l -> if (alreadyMarked) l.text else (mark(l.type) ?: "") + l.text }
    }

    /** A step that ran a tool (as opposed to a planner reply, a message or an error report). */
    private fun isToolStep(step: Step): Boolean =
        step.metadata?.tool_call?.name?.isNotBlank() == true || step.generic != null || step.run_command != null ||
            step.view_file != null || step.code_action != null || step.mcp_tool != null

    /**
     * Extracts a domain ToolCall from a typed Step protobuf model without regex.
     */
    private fun extractToolCallFromStep(step: Step, stepIndex: Int): ToolCall? {
        val meta = step.metadata
        val tcMeta = meta?.tool_call

        val argsMap: Map<String, String> = step.generic?.args ?: emptyMap()

        val rawName = tcMeta?.name?.takeIf { it.isNotBlank() }
            ?: when (step.type) {
                CortexStepType.CORTEX_STEP_TYPE_RUN_COMMAND -> "run_command"
                CortexStepType.CORTEX_STEP_TYPE_VIEW_FILE -> "view_file"
                CortexStepType.CORTEX_STEP_TYPE_CODE_ACTION -> "code_action"
                CortexStepType.CORTEX_STEP_TYPE_LIST_DIRECTORY -> "list_dir"
                CortexStepType.CORTEX_STEP_TYPE_GREP_SEARCH -> "grep_search"
                CortexStepType.CORTEX_STEP_TYPE_FIND -> "find"
                CortexStepType.CORTEX_STEP_TYPE_SEARCH_WEB -> "search_web"
                CortexStepType.CORTEX_STEP_TYPE_READ_URL_CONTENT, CortexStepType.CORTEX_STEP_TYPE_READ_RESOURCE -> "read_url"
                CortexStepType.CORTEX_STEP_TYPE_GENERATE_IMAGE -> "generate_image"
                CortexStepType.CORTEX_STEP_TYPE_MCP_TOOL -> "call_mcp_tool"
                CortexStepType.CORTEX_STEP_TYPE_ASK_QUESTION -> "ask_question"
                else -> when {
                    step.run_command != null -> "run_command"
                    step.view_file != null -> "view_file"
                    step.code_action != null -> "code_action"
                    step.write_to_file != null -> "write_to_file"
                    step.list_directory != null -> "list_dir"
                    step.grep_search != null -> "grep_search"
                    step.find != null -> "find"
                    step.search_web != null -> "search_web"
                    step.read_url_content != null -> "read_url"
                    step.generate_image != null -> "generate_image"
                    step.mcp_tool != null -> "call_mcp_tool"
                    step.ask_question != null || step.requested_interaction?.ask_question != null -> "ask_question"
                    else -> meta?.tool_summary?.takeIf { it.isNotBlank() } ?: "unknown_tool"
                }
            }

        val toolType = when (rawName) {
            "run_command", "bash", "terminal" -> ToolType.BASH
            "view_file", "read_file" -> ToolType.VIEW_FILE
            "write_file", "write_to_file", "replace_file_content", "multi_replace_file_content", "edit_file", "code_action", "codeaction" -> ToolType.EDIT_FILE
            "list_dir", "list_directory" -> ToolType.LIST_DIR
            "grep_search" -> ToolType.GREP_SEARCH
            "find", "find_by_name" -> ToolType.FIND
            "search_web" -> ToolType.SEARCH_WEB
            "read_url", "read_url_content", "read_resource" -> ToolType.READ_URL
            "generate_image" -> ToolType.GENERATE_IMAGE
            "call_mcp_tool", "mcp_tool" -> ToolType.MCP
            "ask_choices", "ask_question", "user_choice" -> ToolType.ASK_CHOICE
            "system_notice", "system_notification", "system_message" -> ToolType.SYSTEM_NOTIFICATION
            else -> if (rawName.startsWith("mcp_")) ToolType.MCP else ToolType.UNKNOWN
        }

        val toolId = stepIndex.toString()
        // proto strings are "" when unset: an empty uri is no uri (else cards said "[Output at ]")
        val fullOutputUri = step.generic?.result?.full_output_uri?.takeIf { it.isNotBlank() }

        val runCmd = step.run_command
        val codeAct = step.code_action
        val viewF = step.view_file
        val listDir = step.list_directory
        val searchW = step.search_web
        val grepS = step.grep_search
        val findF = step.find
        val readUrl = step.read_url_content
        val genImg = step.generate_image
        val mcp = step.mcp_tool
        val askQ = step.ask_question

        var command = ""
        var output = ""
        var exitCode: Int? = null
        var questionnaire: ChoiceQuestionnaire? = null
        var firstLine: Int? = null

        // the CLI's read_file of a whole file or an image comes as a view_file step: drawn like one (file name, lines)
        when (if (rawName == "read_file" && viewF != null) "view_file" else rawName) {
            "run_command", "bash", "terminal" -> {
                val cmd = runCmd?.command_line?.takeIf { it.isNotBlank() }
                    ?: runCmd?.proposed_command_line?.takeIf { it.isNotBlank() }
                    ?: argsMap["CommandLine"]
                    ?: meta?.tool_summary?.takeIf { it.isNotBlank() }
                    ?: "run_command"
                command = cmd
                output = runCmd?.combined_output?.full?.takeIf { it.isNotBlank() }
                    ?: runCmd?.stdout ?: ""
                // sent to the background (its result comes later as a "task finished" message)
                step.task_details?.takeIf { it.id.isNotBlank() }?.let { t ->
                    val note = L.chat.trajectoryEngine.movedToBackground(t.id.substringAfterLast('/'))
                    output = if (output.isBlank()) note else note + "\n\n" + output
                }
                exitCode = runCmd?.exit_code
            }
            "view_file" -> {
                val rawPath = (argsMap["AbsolutePath"]
                    ?: viewF?.absolute_path_uri
                    ?: "").removePrefix("file://")
                val fileName = rawPath.substringAfterLast('/').ifBlank { rawPath }
                // 0 is an unset proto field, not a line ("checker.png (lines 0-0)")
                val startLine = argsMap["StartLine"]?.toIntOrNull() ?: viewF?.start_line?.takeIf { it > 0 }
                val endLine = argsMap["EndLine"]?.toIntOrNull() ?: viewF?.end_line?.takeIf { it > 0 }
                val lineRange = if (startLine != null && endLine != null) " (lines $startLine-$endLine)"
                    else if (endLine != null) " (lines 1-$endLine)"
                    else ""
                command = if (fileName.isNotBlank()) "$fileName$lineRange" else if (meta?.tool_summary?.isNotBlank() == true) meta.tool_summary else "view_file"
                output = viewF?.content?.takeIf { it.isNotBlank() }
                    ?: fullOutputUri?.let { "[File content at $it]" }
                    ?: ""
                // the file's text gets line numbers on the card: its own when it comes numbered, else from the range read
                if (viewF?.content?.isNotBlank() == true && !TIMING_HEADER.containsMatchIn(output)) {
                    val numbered = NumberedLines.strip(output)
                    if (numbered != null) { firstLine = numbered.first; output = numbered.second } else firstLine = startLine ?: 1
                }
            }
            "write_to_file" -> {
                val rawPath = (argsMap["TargetFile"]
                    ?: codeAct?.action_spec?.create_file?.path?.absolute_uri
                    ?: codeAct?.action_result?.edit?.absolute_uri
                    ?: "").removePrefix("file://")
                val fileName = rawPath.substringAfterLast('/').ifBlank { rawPath }
                val codeContent = argsMap["CodeContent"] ?: ""
                val diff = signedDiff(codeAct?.action_result?.edit?.diff?.unified_diff)
                command = if (fileName.isNotBlank()) fileName else if (meta?.tool_summary?.isNotBlank() == true) meta.tool_summary else "write_to_file"
                output = if (!diff.isNullOrBlank()) diff else codeContent
            }
            "replace_file_content" -> {
                val rawPath = (argsMap["TargetFile"]
                    ?: codeAct?.action_spec?.command?.file_?.absolute_uri
                    ?: codeAct?.action_result?.edit?.absolute_uri
                    ?: "").removePrefix("file://")
                val fileName = rawPath.substringAfterLast('/').ifBlank { rawPath }
                val startLine = argsMap["StartLine"]?.toIntOrNull() ?: codeAct?.action_spec?.command?.line_range?.start_line?.takeIf { it > 0 }
                val endLine = argsMap["EndLine"]?.toIntOrNull() ?: codeAct?.action_spec?.command?.line_range?.end_line?.takeIf { it > 0 }
                val lineRange = if (startLine != null && endLine != null) " (lines $startLine-$endLine)" else ""
                command = if (fileName.isNotBlank()) "$fileName$lineRange" else if (meta?.tool_summary?.isNotBlank() == true) meta.tool_summary else "replace_file_content"
                val diff = signedDiff(codeAct?.action_result?.edit?.diff?.unified_diff)
                output = if (!diff.isNullOrBlank()) diff else run {
                    val target = argsMap["TargetContent"] ?: ""
                    val replacement = argsMap["ReplacementContent"] ?: ""
                    if (target.isNotBlank() || replacement.isNotBlank()) {
                        "--- Target (${startLine ?: 1}-${endLine ?: "?"}):\n$target\n\n+++ Replacement:\n$replacement"
                    } else ""
                }
            }
            "multi_replace_file_content" -> {
                val rawPath = (argsMap["TargetFile"]
                    ?: codeAct?.action_spec?.command?.file_?.absolute_uri
                    ?: codeAct?.action_result?.edit?.absolute_uri
                    ?: "").removePrefix("file://")
                val fileName = rawPath.substringAfterLast('/').ifBlank { rawPath }
                command = if (fileName.isNotBlank()) "$fileName (multi-replace)" else if (meta?.tool_summary?.isNotBlank() == true) meta.tool_summary else "multi_replace_file_content"
                val diff = signedDiff(codeAct?.action_result?.edit?.diff?.unified_diff)
                output = if (!diff.isNullOrBlank()) diff else (argsMap["ReplacementChunks"] ?: "")
            }
            "list_dir" -> {
                val rawDir = (argsMap["DirectoryPath"]
                    ?: listDir?.directory_path_uri
                    ?: "").removePrefix("file://")
                val dirName = rawDir.substringAfterLast('/').ifBlank { rawDir }
                command = if (dirName.isNotBlank()) dirName else if (meta?.tool_summary?.isNotBlank() == true) meta.tool_summary else "list_dir"
                output = if (listDir != null && listDir.results.isNotEmpty()) {
                    listDir.results.joinToString("\n") { entry ->
                        val icon = if (entry.is_dir) "📁" else "📄"
                        val size = if (entry.size_bytes > 0L) " (${entry.size_bytes} B)" else ""
                        "$icon ${entry.name}$size"
                    }
                } else if (listDir != null && listDir.children.isNotEmpty()) {
                    listDir.children.joinToString("\n") { "📄 $it" }
                } else ""
            }
            "grep_search" -> {
                val query = argsMap["Query"] ?: grepS?.query ?: ""
                val searchPath = (argsMap["SearchPath"]
                    ?: grepS?.search_path_uri
                    ?: "").removePrefix("file://")
                val pathDisplay = searchPath.substringAfterLast('/').ifBlank { searchPath }
                command = if (query.isNotBlank() && pathDisplay.isNotBlank()) "\"$query\" in $pathDisplay"
                    else if (query.isNotBlank()) query
                    else if (meta?.tool_summary?.isNotBlank() == true) meta.tool_summary
                    else "grep_search"
                output = if (grepS != null && grepS.results.isNotEmpty()) {
                    grepS.results.joinToString("\n") { "${it.relative_path.ifBlank { it.absolute_path }}:${it.line_number}: ${it.content}" }
                } else {
                    grepS?.raw_output ?: grepS?.command_run ?: ""
                }
            }
            "find", "find_by_name" -> {
                val pattern = argsMap["Pattern"] ?: findF?.pattern ?: "*"
                val dir = (argsMap["SearchDirectory"] ?: findF?.search_directory ?: "").removePrefix("file://").substringAfterLast('/')
                command = if (dir.isNotBlank()) "$pattern in $dir" else "find $pattern"
                output = findF?.truncated_output?.takeIf { it.isNotBlank() } ?: findF?.raw_output ?: findF?.command_run ?: ""
            }
            "search_web" -> {
                val query = argsMap["query"] ?: searchW?.query ?: ""
                val metaSummary = meta?.tool_summary ?: ""
                command = if (query.isNotBlank()) query else if (metaSummary.isNotBlank()) metaSummary else "search_web"
                output = buildString {
                    if (searchW != null && searchW.summary.isNotBlank()) {
                        append(searchW.summary)
                    }
                    if (searchW != null && searchW.web_documents.isNotEmpty()) {
                        if (isNotEmpty()) append("\n\n")
                        searchW.web_documents.forEach { r ->
                            append("• ${r.title} (${r.url})\n  ${r.summary.ifBlank { r.text }}\n")
                        }
                    }
                }
            }
            "read_url", "read_url_content" -> {
                val url = argsMap["Url"] ?: readUrl?.url ?: ""
                val metaSummary = meta?.tool_summary ?: ""
                command = if (url.isNotBlank()) url else if (metaSummary.isNotBlank()) metaSummary else "read_url"
                output = readUrl?.web_document?.text?.takeIf { it.isNotBlank() } ?: readUrl?.web_document?.summary ?: ""
            }
            "generate_image" -> {
                val prompt = argsMap["Prompt"] ?: genImg?.prompt ?: ""
                val metaSummary = meta?.tool_summary ?: ""
                command = if (prompt.isNotBlank()) prompt else if (metaSummary.isNotBlank()) metaSummary else "generate_image"
                val inlineBytes = genImg?.generated_media?.inline_data
                val imageBase64 = genImg?.generated_image?.base64_data?.takeIf { it.isNotBlank() } ?: ""

                // the picture is kept as a file (the card shows file:// images); a data uri only if it cannot be stored
                output = when {
                    inlineBytes != null && inlineBytes.size > 0 -> {
                        val mime = genImg?.generated_media?.mime_type?.takeIf { it.isNotBlank() } ?: "image/png"
                        ai.antigem.data.media.InlineMediaStore.fileForBytes(inlineBytes.toByteArray(), mime)
                            ?.let { "file://${it.absolutePath}" }
                            ?: "data:$mime;base64,${inlineBytes.base64()}"
                    }
                    imageBase64.isNotBlank() -> {
                        val mime = genImg?.generated_image?.mime_type?.takeIf { it.isNotBlank() } ?: "image/png"
                        ai.antigem.data.media.InlineMediaStore.storedDataUri("data:$mime;base64,$imageBase64")
                    }
                    genImg?.generated_media?.uri?.isNotBlank() == true -> {
                        genImg.generated_media.uri
                    }
                    genImg?.generated_image?.uri?.isNotBlank() == true -> {
                        genImg.generated_image.uri
                    }
                    else -> ""
                }
            }
            "call_mcp_tool" -> {
                val sName = argsMap["ServerName"] ?: mcp?.server_name ?: ""
                val tName = argsMap["ToolName"] ?: mcp?.tool_call?.name ?: ""
                val metaSummary = meta?.tool_summary ?: ""
                command = if (sName.isNotBlank() && tName.isNotBlank()) "$sName / $tName" else if (tName.isNotBlank()) tName else if (metaSummary.isNotBlank()) metaSummary else "call_mcp_tool"
                output = mcp?.result_string?.takeIf { it.isNotBlank() }
                    ?: mcp?.result_uri?.takeIf { it.isNotBlank() }?.let { "[Result at $it]" }
                    ?: ""
            }
            "ask_choices", "ask_question", "user_choice" -> {
                val askQuestions = askQ?.questions?.takeIf { it.isNotEmpty() }
                    ?: step.requested_interaction?.ask_question?.questions?.takeIf { it.isNotEmpty() }

                val titleText = meta?.tool_action?.takeIf { it.isNotBlank() }
                    ?: meta?.tool_summary?.takeIf { it.isNotBlank() }
                    ?: L.chat.trajectoryEngine.questionnaire

                if (askQuestions != null && askQuestions.isNotEmpty()) {
                    questionnaire = ChoiceQuestionnaire.fromProto(
                        title = titleText,
                        questions = askQuestions,
                        description = meta?.tool_action?.takeIf { it != titleText }
                    )
                }
                command = titleText

                val completedResponses = step.completed_interactions
                    .mapNotNull { it.response?.ask_question?.responses }
                    .flatten()
                    .filter { it.question.isNotBlank() }

                if (completedResponses.isNotEmpty()) {
                    output = completedResponses.joinToString("\n\n") { resp ->
                        val selectedIds = resp.selected_option_ids
                        val matchedOpts = resp.options.filter { opt -> selectedIds.contains(opt.id) || selectedIds.contains(opt.text) }
                        val answerText = when {
                            resp.skipped -> L.chat.trajectoryEngine.skipped
                            matchedOpts.isNotEmpty() -> matchedOpts.joinToString(", ") { it.text }
                            resp.write_in_response.isNotBlank() -> "Other: \"${resp.write_in_response}\""
                            selectedIds.isNotEmpty() -> selectedIds.joinToString(", ")
                            else -> L.chat.trajectoryEngine.submitted
                        }
                        "• ${resp.question}: $answerText"
                    }
                } else if (askQuestions != null && askQuestions.isNotEmpty()) {
                    val answeredQuestions = askQuestions.filter { it.selected_option_ids.isNotEmpty() || it.write_in_response.isNotBlank() || it.skipped }
                    if (answeredQuestions.isNotEmpty()) {
                        output = answeredQuestions.joinToString("\n\n") { q ->
                            val matchedOpts = q.options.filter { opt -> q.selected_option_ids.contains(opt.id) || q.selected_option_ids.contains(opt.text) }
                            val answerText = when {
                                q.skipped -> L.chat.trajectoryEngine.skipped
                                matchedOpts.isNotEmpty() -> matchedOpts.joinToString(", ") { it.text }
                                q.write_in_response.isNotBlank() -> "Other: \"${q.write_in_response}\""
                                q.selected_option_ids.isNotEmpty() -> q.selected_option_ids.joinToString(", ")
                                else -> L.chat.trajectoryEngine.submitted
                            }
                            "• ${q.question}: $answerText"
                        }
                    } else {
                        output = askQuestions.joinToString("\n\n") { q ->
                            "${q.question}\n" + q.options.joinToString("\n") { opt -> "• ${opt.text}" }
                        }
                    }
                }
            }
            else -> {
                // read_file / write_file (agy CLI tools): the file name, like the other file cards
                val filePath = if (rawName == "read_file" || rawName == "write_file") argsMap["Path"] ?: argsMap["AbsolutePath"] else null
                command = filePath?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                    ?: renderTitle(step.generic?.result?.step_render_info)
                    ?: meta?.tool_action?.takeIf { it.isNotBlank() }
                    ?: meta?.tool_summary?.takeIf { it.isNotBlank() }
                    ?: rawName
                // the tool's own text result ("Command exited with code N.", file contents, a reply…)
                output = step.generic?.result?.result?.takeIf { it.isNotBlank() }
                    ?: fullOutputUri?.let { "[Output at $it]" } ?: ""
                exitCode = GENERIC_EXIT_CODE.find(output.take(300))?.groupValues?.get(1)?.toIntOrNull()
            }
        }

        if (command.isBlank()) {
            command = meta?.tool_action?.ifBlank { meta.tool_summary.ifBlank { rawName } } ?: rawName
        }

        // the hub starts a result with when it was made ("Created At: … / Completed At: …"): the card shows the time
        output = output.replace(TIMING_HEADER, "")

        // a call the hub could not run (unknown tool, arguments that are not valid JSON): say so instead of "no output"
        if (output.isBlank() && step.status == CortexStepStatus.CORTEX_STEP_STATUS_INVALID) {
            val call = mcp?.tool_call?.takeIf { it.invalid_json_err.isNotBlank() || it.invalid_json_str.isNotBlank() } ?: tcMeta
            output = call?.invalid_json_err?.takeIf { it.isNotBlank() }
                ?: call?.invalid_json_str?.takeIf { it.isNotBlank() }?.let { L.chat.trajectoryEngine.invalidArguments(it) }
                ?: L.chat.trajectoryEngine.invalidToolCall
        }

        val status = when (step.status) {
            CortexStepStatus.CORTEX_STEP_STATUS_DONE -> {
                userRespondedStepIndices.remove(stepIndex)
                "SUCCESS"
            }
            CortexStepStatus.CORTEX_STEP_STATUS_ERROR -> {
                userRespondedStepIndices.remove(stepIndex)
                "FAILED"
            }
            CortexStepStatus.CORTEX_STEP_STATUS_CANCELED -> {
                userRespondedStepIndices.remove(stepIndex)
                when {
                    output.contains("rejected", ignoreCase = true) -> "REJECTED"
                    output.contains("terminated", ignoreCase = true) || output.contains("stopped", ignoreCase = true) -> "TERMINATED"
                    step.requested_interaction != null -> "REJECTED"
                    else -> "TERMINATED"
                }
            }
            CortexStepStatus.CORTEX_STEP_STATUS_INVALID -> {
                // the agent made a call the hub could not run (bad tool or arguments)
                userRespondedStepIndices.remove(stepIndex)
                "FAILED"
            }
            CortexStepStatus.CORTEX_STEP_STATUS_INTERRUPTED,
            CortexStepStatus.CORTEX_STEP_STATUS_CLEARED -> {
                userRespondedStepIndices.remove(stepIndex)
                "TERMINATED"
            }
            CortexStepStatus.CORTEX_STEP_STATUS_WAITING -> {
                if (toolType == ToolType.ASK_CHOICE) {
                    if (userRespondedStepIndices.contains(stepIndex)) "RUNNING" else "AWAITING_CHOICE"
                } else {
                    if (userRespondedStepIndices.contains(stepIndex)) "RUNNING" else "PENDING_APPROVAL"
                }
            }
            CortexStepStatus.CORTEX_STEP_STATUS_RUNNING,
            CortexStepStatus.CORTEX_STEP_STATUS_PENDING,
            CortexStepStatus.CORTEX_STEP_STATUS_GENERATING,
            CortexStepStatus.CORTEX_STEP_STATUS_QUEUED -> {
                if (toolType == ToolType.ASK_CHOICE && !userRespondedStepIndices.contains(stepIndex)) {
                    "AWAITING_CHOICE"
                } else {
                    "RUNNING"
                }
            }
            else -> if (step.requested_interaction != null || toolType == ToolType.ASK_CHOICE) {
                if (userRespondedStepIndices.contains(stepIndex)) "RUNNING" else if (toolType == ToolType.ASK_CHOICE) "AWAITING_CHOICE" else "PENDING_APPROVAL"
            } else "RUNNING"
        }

        val startMs = parseTimestampToMillis(step.metadata?.started_at) ?: parseTimestampToMillis(step.metadata?.created_at)
        val endMs = parseTimestampToMillis(step.metadata?.completed_at) ?: parseTimestampToMillis(step.metadata?.finished_generating_at)
        val toolDurationMs = if (startMs != null && endMs != null && endMs >= startMs) {
            endMs - startMs
        } else null

        return ToolCall(
            id = toolId,
            name = rawName,
            toolType = toolType,
            command = command,
            output = output,
            // the user turned the MCP call down
            status = if (mcp?.user_rejected == true) "REJECTED" else status,
            exitCode = exitCode,
            durationMs = toolDurationMs,
            stepIndex = stepIndex,
            trajectoryId = trajectoryId,
            interactionType = "permission",
            questionnaire = questionnaire,
            // a generated image is the card's own picture (its output)
            images = if (toolType == ToolType.GENERATE_IMAGE) emptyList() else toolImages(step, stepIndex),
            filePath = if (toolType in FILE_TOOL_TYPES) stepPath(step, argsMap) else null,
            firstLine = firstLine?.takeIf { output.isNotBlank() }
        )
    }

    /** The file or folder a file step worked on, as a plain path ("file://" and %-escapes taken off). */
    private fun stepPath(step: Step, args: Map<String, String>): String? {
        val c = step.code_action
        val raw = listOf(
            args["AbsolutePath"], args["Path"], args["TargetFile"], args["DirectoryPath"], args["SearchPath"], args["SearchDirectory"],
            step.view_file?.absolute_path_uri,
            c?.action_spec?.create_file?.path?.absolute_uri, c?.action_spec?.command?.file_?.absolute_uri, c?.action_result?.edit?.absolute_uri,
            step.file_change?.absolute_path_uri, step.view_file_outline?.absolute_path_uri, step.view_code_item?.absolute_uri,
            step.list_directory?.directory_path_uri, step.grep_search?.search_path_uri, step.find?.search_directory
        ).firstOrNull { !it.isNullOrBlank() } ?: return null
        val plain = raw.removePrefix("file://")
        return if ('%' in plain) runCatching { java.net.URLDecoder.decode(plain.replace("+", "%2B"), "UTF-8") }.getOrDefault(plain) else plain
    }

    /**
     * The pictures a tool step returned: a generic tool's media, an MCP tool's images (or the files the hub offloaded
     * them to), an image file viewed, a browser screenshot. Media known only by a blob reference are skipped (the app
     * has no way to fetch them). Inline data is kept as a file, like the user's own pictures.
     */
    private fun toolImages(step: Step, stepIndex: Int): List<ChatAttachment> {
        toolImageCache[stepIndex]?.let { (seen, images) -> if (seen === step) return images }
        val media = ArrayList<exa.language_server_pb.Media>()
        val imageData = ArrayList<exa.language_server_pb.ImageData>()
        // where a source has both (newer Media, older ImageData) they are the same pictures: the Media win
        fun add(m: List<exa.language_server_pb.Media>, d: List<exa.language_server_pb.ImageData>) {
            if (m.isNotEmpty()) media += m else imageData += d
        }
        step.generic?.result?.let { add(it.media, emptyList()) }
        step.mcp_tool?.let { add(it.media, it.images) }
        step.view_file?.let { add(listOfNotNull(it.media_data), listOfNotNull(it.binary_data)) }
        step.capture_browser_screenshot?.let { add(listOfNotNull(it.media_screenshot), listOfNotNull(it.screenshot)) }

        val list = mutableListOf<ChatAttachment>()
        media.forEachIndexed { i, m ->
            val path = m.uri.removePrefix("file://")
            val isImage = m.mime_type.startsWith("image/") || (m.mime_type.isBlank() && path.matches(IMAGE_PATH))
            val hasData = m.inline_data.size > 0
            if (!isImage || (!hasData && path.isBlank())) return@forEachIndexed
            val mime = m.mime_type.ifBlank { "image/png" }
            // inline bytes go straight to a file (no base64 text made and read back); base64 only if that fails
            val file = if (hasData) ai.antigem.data.media.InlineMediaStore.fileForBytes(m.inline_data.toByteArray(), mime) else null
            list += ChatAttachment(
                id = "tool_${stepIndex}_media_$i",
                name = m.display_name.ifBlank { path.substringAfterLast('/') }.ifBlank { "image_${i + 1}" },
                path = path,
                isImage = true,
                mimeType = mime,
                localUri = file?.let { "file://${it.absolutePath}" },
                size = file?.length() ?: 0L,
                base64 = if (hasData && file == null) m.inline_data.base64() else null
            )
        }
        imageData.forEachIndexed { i, d ->
            val path = d.uri.removePrefix("file://")
            if (d.base64_data.isBlank() && path.isBlank()) return@forEachIndexed
            list += ChatAttachment(
                id = "tool_${stepIndex}_img_$i",
                name = d.caption.ifBlank { path.substringAfterLast('/') }.ifBlank { "image_${i + 1}" },
                path = path,
                isImage = true,
                mimeType = d.mime_type.ifBlank { "image/png" },
                base64 = d.base64_data.ifBlank { null }
            )
        }
        if (list.isEmpty()) {
            step.mcp_tool?.result_string?.let { text ->
                OFFLOADED_IMAGE.findAll(text).forEachIndexed { i, m ->
                    val path = m.groupValues[1].removePrefix("file://")
                    list += ChatAttachment(id = "tool_${stepIndex}_file_$i", name = path.substringAfterLast('/'), path = path, isImage = true)
                }
            }
        }
        if (list.isEmpty()) {
            // nothing to keep: a step without pictures is not held in memory (finding none again is cheap)
            toolImageCache.remove(stepIndex)
            return emptyList()
        }
        val images = ai.antigem.data.media.InlineMediaStore.stored(list)
        toolImageCache[stepIndex] = step to images
        return images
    }

    /**
     * The chat turn of a user-input step. A request sent by a voice call shows what was said (and the voice's line),
     * without the call's prompt scaffolding or the speech clips; the full prompt stays in [ChatTurn.User.rawText].
     */
    private fun userTurnOf(step: Step, stepIndex: Int): ChatTurn.User {
        val userText = extractUserText(step.user_input)
        val tags = step.user_input?.tags.orEmpty()
        val clientMessageId = tags.firstOrNull { it.startsWith(CLIENT_MSG_TAG_PREFIX) }?.removePrefix(CLIENT_MSG_TAG_PREFIX)?.takeIf { it.isNotBlank() }
        val createdAt = parseTimestampToMillis(step.metadata?.created_at)?.takeIf { it > 0 }
        val voice = VoiceTurn.parse(userText, tags)
        // files sent by path are listed in the message's hidden text: shown as cards (the text keeps the list, hidden
        // on screen, so editing the message brings the files back)
        val attachments = extractUserAttachments(step.user_input, stepIndex) +
            ai.antigem.data.files.AttachedFiles.extract(userText, "att_$stepIndex").second
        if (voice == null) return ChatTurn.User(stepIndex = stepIndex, text = userText, attachments = attachments, createdAt = createdAt, clientMessageId = clientMessageId)
        return ChatTurn.User(
            stepIndex = stepIndex,
            text = voice.spoken.ifBlank { "Voice request" },
            attachments = attachments.filterNot { it.isAudio },
            createdAt = createdAt,
            viaVoice = true,
            voiceLine = voice.voiceLine,
            rawText = userText,
            clientMessageId = clientMessageId
        )
    }

    private fun extractUserText(userInput: CortexStepUserInput?): String {
        if (userInput == null) return ""
        // a prompt with Antigravity slash commands: the hub's own copy of it (user_response) runs the command and the
        // text together ("/grill-mewhat is this"), so it is shown from its items instead
        if (userInput.items.any { it.item?.slash_command != null }) return itemsText(userInput.items)
        val direct = userInput.user_response.takeIf { it.isNotBlank() }
            ?: userInput.query.takeIf { it.isNotBlank() }
            ?: ""
        if (direct.isNotBlank()) return direct
        return itemsText(userInput.items)
    }

    /**
     * What a prompt's items say: its text, with Antigravity slash commands (sent as scope items, see
     * SlashCommandsCache.leadingCommands) shown as typed, "/compact focus on the API".
     */
    private fun itemsText(items: List<exa.language_server_pb.TextOrScopeItem>): String {
        val out = StringBuilder()
        var afterCommand = false
        for (item in items) {
            val command = item.item?.slash_command?.info?.name?.takeIf { it.isNotBlank() }
            val part = command?.let { "/$it" } ?: item.text.takeIf { it.isNotBlank() } ?: continue
            if (out.isNotEmpty()) out.append(if (afterCommand) " " else "\n")
            out.append(if (afterCommand && command == null) part.trimStart() else part)
            afterCommand = command != null
        }
        return out.toString()
    }

    private fun extractUserAttachments(userInput: CortexStepUserInput?, stepIndex: Int): List<ChatAttachment> {
        if (userInput == null) return emptyList()
        val list = mutableListOf<ChatAttachment>()

        userInput.media.forEachIndexed { idx, media ->
            val resolvedMime = media.mime_type
            val cleanUri = (media.uri).removePrefix("file://")
            val base64Data = if (media.inline_data.size > 0) media.inline_data.base64() else ""
            if (resolvedMime.isBlank() && cleanUri.isBlank() && base64Data.isBlank()) {
                return@forEachIndexed
            }
            val isAud = resolvedMime.startsWith("audio/") || cleanUri.endsWith(".m4a", true) || cleanUri.endsWith(".mp3", true) || cleanUri.endsWith(".wav", true) || cleanUri.endsWith(".ogg", true)
            val isImg = resolvedMime.startsWith("image/") || cleanUri.endsWith(".png", true) || cleanUri.endsWith(".jpg", true) || cleanUri.endsWith(".jpeg", true) || cleanUri.endsWith(".webp", true) || cleanUri.endsWith(".gif", true) || cleanUri.endsWith(".svg", true)
            val dur = (media.duration_seconds).toInt()
            val resolvedName = when {
                media.display_name.isNotBlank() && !media.display_name.startsWith("attachment_") -> media.display_name
                media.description.isNotBlank() -> media.description
                isAud -> if (dur > 0) {
                    val mins = dur / 60
                    val secs = dur % 60
                    "Voice Note (${String.format("%d:%02d", mins, secs)})"
                } else "Voice Note"
                isImg -> "Image"
                else -> "attachment_$idx"
            }
            list.add(
                ChatAttachment(
                    id = "att_${stepIndex}_$idx",
                    name = resolvedName,
                    path = cleanUri,
                    isImage = isImg,
                    isAudio = isAud,
                    durationSeconds = dur,
                    mimeType = resolvedMime.ifBlank { if (isAud) "audio/mp4" else if (isImg) "image/jpeg" else "" },
                    base64 = if (base64Data.isNotBlank()) base64Data else null
                )
            )
        }

        userInput.images.forEachIndexed { idx, img ->
            val cleanUri = (img.uri).removePrefix("file://")
            val base64Data = img.base64_data
            if (cleanUri.isNotBlank() || base64Data.isNotBlank()) {
                val mime = img.mime_type.takeIf { it.isNotBlank() } ?: "image/jpeg"
                list.add(
                    ChatAttachment(
                        id = "att_${stepIndex}_img_$idx",
                        name = img.caption.takeIf { it.isNotBlank() } ?: "Image",
                        path = cleanUri,
                        isImage = true,
                        isAudio = false,
                        durationSeconds = 0,
                        mimeType = mime,
                        base64 = if (base64Data.isNotBlank()) base64Data else null
                    )
                )
            }
        }

        // pictures and voice notes sent as data: kept as files, the message holds only their path
        return ai.antigem.data.media.InlineMediaStore.stored(list)
    }

    private fun extractTitleFromSystemMessage(msgText: String): String {
        val clean = msgText.trim()
        if (clean.startsWith("Schedule timer:", ignoreCase = true) || clean.startsWith("Schedule timer", ignoreCase = true)) {
            return L.chat.trajectoryEngine.scheduleTimer
        }
        if (clean.startsWith("Timer has expired", ignoreCase = true)) {
            return L.chat.trajectoryEngine.timerExpired
        }
        if (clean.startsWith("Task completed:", ignoreCase = true)) {
            return L.chat.trajectoryEngine.taskCompleted
        }
        if (clean.contains("[Message]", ignoreCase = true)) {
            val prefix = clean.substringBefore("[Message]").trim().removeSuffix(":")
            if (prefix.isNotBlank() && prefix.length <= 40) {
                return prefix
            }
            return L.chat.trajectoryEngine.systemNotification
        }
        val firstLine = clean.lines().firstOrNull()?.trim() ?: ""
        if (firstLine.contains(":") && firstLine.indexOf(":") in 3..40) {
            val candidate = firstLine.substringBefore(":").trim()
            if (!candidate.contains("\n") && candidate.length <= 40) {
                return candidate
            }
        }
        return if (firstLine.isNotBlank() && firstLine.length <= 40) firstLine else L.chat.trajectoryEngine.systemNotification
    }
}

/**
 * The error, if it says anything. Cloud chats (Antigravity Remote Agents) send an empty `last_step_error` (and may send
 * empty step errors) with every frame; taken as an error, every reply showed "Agent Execution Error" while it ran.
 */
internal fun CortexErrorDetails?.realError(): CortexErrorDetails? = this?.takeIf {
    it.user_error_message.isNotBlank() || it.short_error.isNotBlank() || it.full_error.isNotBlank() ||
        it.model_error_message.isNotBlank() || it.details.isNotBlank() || it.error_code != 0 || it.structured_error_parts.isNotEmpty()
}
