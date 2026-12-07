package ai.antigem.ui.office

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.MicOff
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Send
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.jarvis.AndroidSpeechTranscriber
import ai.antigem.data.jarvis.JarvisTasks
import ai.antigem.data.office.OfficeActionItem
import ai.antigem.data.office.OfficeMeeting
import ai.antigem.data.office.OfficeTasks
import ai.antigem.data.office.RoleAgentStore
import ai.antigem.domain.model.RoleAgent
import ai.antigem.ui.chat.ChatViewModelHolder
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.i18n.L
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin

/** Live work condition of a role agent in the office (Hermes3D's agent-state model, simplified). */
private enum class Presence { OFFLINE, IDLE, FOCUSED, SPEAKING }

private val presenceColor = mapOf(
    Presence.OFFLINE to Color(0xFF9AA0A6),
    Presence.IDLE to Color(0xFF5B8DEF),
    Presence.FOCUSED to Color(0xFF34C759),
    Presence.SPEAKING to Color(0xFFFFB020)
)

private val palette = listOf(
    Color(0xFF5B8DEF), Color(0xFF34C759), Color(0xFFFF9500),
    Color(0xFFAF52DE), Color(0xFFFF6482), Color(0xFF2EC4B6)
)

private fun agentColor(agent: RoleAgent): Color = palette[((agent.colorIndex % palette.size) + palette.size) % palette.size]

/** Desk order on the floor and in the team list: exec first, then tech, then growth, then the rest. */
private fun divisionOrder(division: String): Int = when (division.lowercase()) {
    "exec" -> 0
    "tech" -> 1
    "growth" -> 2
    else -> 3
}

private fun initialsOf(agent: RoleAgent): String {
    val words = agent.displayName.split(Regex("\\s+")).filter { it.isNotBlank() }
    return words.take(2).joinToString("") { it.first().uppercase() }.ifBlank { "AI" }
}

/**
 * The virtual office, inside AntiGem: every role agent sits at its own desk (isometric floor), with its live
 * state — focused when its chat is streaming or it has a Jarvis task running, idle otherwise. During a meeting
 * the participants move to the table, the current speaker is highlighted, and the transcript, minutes and
 * action items (the office task board) live on this screen. Hermes3D's meeting-room workflow, native edition.
 */
@Composable
fun OfficeScreen(onClose: () -> Unit, onOpenChat: (RoleAgent) -> Unit) {
    val context = LocalContext.current
    val vm = remember { ChatViewModelHolder.get(context.applicationContext as Application) }
    val scope = rememberCoroutineScope()
    val agents by RoleAgentStore.agents.collectAsState()
    val sortedAgents = remember(agents) {
        agents.sortedWith(
            compareBy<RoleAgent>(
                { divisionOrder(it.division) },
                { it.department.lowercase() },
                { it.name.lowercase() }
            )
        )
    }
    val isStreaming by vm.isStreaming.collectAsState()
    val currentConv by vm.currentConversation.collectAsState()
    val jarvisTasks by JarvisTasks.tasks.collectAsState()
    val meetingState by OfficeMeeting.state.collectAsState()
    val speakerPhase by OfficeMeeting.speakerPhase.collectAsState()
    val taskBoard by OfficeTasks.tasks.collectAsState()
    var showStart by remember { mutableStateOf(false) }
    var askTarget by remember { mutableStateOf<RoleAgent?>(null) }
    var interjection by remember { mutableStateOf("") }
    var meetView by remember { mutableStateOf(false) }
    var mutedAgents by remember { mutableStateOf<Set<String>>(emptySet()) }
    var listening by remember { mutableStateOf(false) }
    var voiceHint by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(mutedAgents) { OfficeMeeting.setMuted(mutedAgents) }
    val transcriber = remember {
        AndroidSpeechTranscriber(context.applicationContext) { Locale.getDefault().toLanguageTag() }
    }
    val micLevel by transcriber.latestAmplitude.collectAsState()
    DisposableEffect(Unit) { onDispose { transcriber.cancelTranscriptionSession() } }
    // Spoken sentences collect here and go to the meeting as one line after a pause (like a person
    // finishing a thought), instead of fragment-by-fragment dictation. Naming an agent ("DEV, ...")
    // routes the line straight to that agent, like speaking to someone in the room.
    val hindiAliases = mapOf(
        "ceo" to listOf("सीईओ"), "cto" to listOf("सीटीओ"), "dev" to listOf("डेव"),
        "hr" to listOf("एचआर"), "qa" to listOf("क्यूए")
    )
    var speechBuffer by remember { mutableStateOf("") }
    var flushJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val flushSpeech: () -> Unit = {
        val text = speechBuffer.trim()
        speechBuffer = ""
        interjection = ""
        if (text.isNotBlank()) {
            if (OfficeMeeting.isRunning) {
                val lower = text.lowercase()
                val addressed = sortedAgents.filter { it.enabled }.mapNotNull { agent ->
                    val tokens = (listOf(
                        agent.name,
                        agent.displayName.substringBefore("—").trim(),
                        agent.role.substringBefore(" ").trim()
                    ) + hindiAliases[agent.rosterKey].orEmpty())
                        .filter { it.length >= 2 }.distinctBy { it.lowercase() }
                    val token = tokens.firstOrNull { lower.startsWith(it.lowercase()) } ?: return@mapNotNull null
                    agent to token
                }.maxByOrNull { it.second.length }
                if (addressed != null) {
                    val rest = text.substring(addressed.second.length).trim().trim(',', ':', '!', '?')
                    // Calling another agent by name while one is mid-thought: stop that one, the named agent answers now.
                    val currentSpeaker = (OfficeMeeting.state.value as? OfficeMeeting.State.Running)?.session?.currentSpeakerId
                    if (addressed.first.id != currentSpeaker && speakerPhase == "thinking") {
                        OfficeMeeting.interrupt()
                    }
                    OfficeMeeting.sayTo(addressed.first.id, rest.ifBlank { text })
                } else {
                    OfficeMeeting.say(text)
                }
            } else {
                interjection = text
            }
        }
    }
    val scheduleFlush: () -> Unit = {
        flushJob?.cancel()
        flushJob = scope.launch {
            delay(2_500)
            flushSpeech()
        }
    }
    // True when the mic only heard the agent's own voice through the speaker (echo, not the user).
    fun isEchoOfAgentSpeech(heard: String): Boolean {
        val spoken = OfficeMeeting.lastSpoken.value.lowercase()
        if (spoken.isBlank()) return false
        val heardWords = heard.lowercase().split(Regex("[^\\p{L}0-9]+")).filter { it.length > 2 }.toSet()
        if (heardWords.isEmpty()) return false
        val spokenWords = spoken.split(Regex("[^\\p{L}0-9]+")).filter { it.length > 2 }.toSet()
        if (spokenWords.isEmpty()) return false
        return heardWords.count { it in spokenWords }.toFloat() / heardWords.size > 0.45f
    }

    val startListening: () -> Unit = {
        // Barge-in: speaking up while an agent talks stops it and takes the floor.
        OfficeMeeting.interrupt()
        listening = true
        voiceHint = null
        transcriber.startTranscriptionSession(
            scope,
            onPartialText = { partial ->
                if (speakerPhase != "speaking") {
                    interjection = listOf(speechBuffer, partial).filter { it.isNotBlank() }.joinToString(" ")
                }
            },
            onFinalText = { final ->
                if (final.isNotBlank()) {
                    if (speakerPhase == "speaking" && isEchoOfAgentSpeech(final)) {
                        // the mic heard the agent's own voice through the speaker — ignore it
                    } else {
                        // genuine speech (a barge-in while an agent talks counts too)
                        if (speakerPhase == "speaking") OfficeMeeting.interrupt()
                        speechBuffer = listOf(speechBuffer, final.trim()).filter { it.isNotBlank() }.joinToString(" ")
                        interjection = speechBuffer
                        scheduleFlush()
                    }
                }
            },
            onError = {
                listening = false
                voiceHint = L.office.voiceNotAvailable
            }
        )
    }
    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startListening() else voiceHint = L.office.voiceNotAvailable
    }
    // No mic button: the user's mic opens automatically with the meeting and stays open the whole time.
    // While an agent speaks, transcripts of the agent's own voice are filtered out as echo instead.
    val ensureListening: () -> Unit = {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            if (!listening) startListening()
        } else {
            micLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    val session = when (val s = meetingState) {
        is OfficeMeeting.State.Running -> s.session
        is OfficeMeeting.State.Done -> s.session
        is OfficeMeeting.State.Idle -> null
    }
    val meetingRunning = meetingState is OfficeMeeting.State.Running

    // The mic follows the meeting: on when it starts, off when it ends (no button to press).
    LaunchedEffect(meetingRunning) {
        if (meetingRunning) {
            meetView = true
            ensureListening()
        } else if (listening) {
            listening = false
            flushJob?.cancel()
            transcriber.cancelTranscriptionSession()
            speechBuffer = ""
            interjection = ""
        }
    }
    val participants = remember(session?.participantIds) {
        session?.participantIds?.mapNotNull { id -> agents.firstOrNull { it.id == id } }.orEmpty()
    }

    fun presenceOf(agent: RoleAgent): Presence {
        if (!agent.enabled) return Presence.OFFLINE
        if (meetingRunning && session?.currentSpeakerId == agent.id) {
            return if (speakerPhase == "speaking") Presence.SPEAKING else Presence.FOCUSED
        }
        val onItsChat = currentConv != null &&
            RoleAgentStore.roleIdForChat(currentConv?.id) == agent.id && isStreaming
        val jarvisWorking = agent.preferredAgent != null &&
            jarvisTasks.any { it.active && it.agent == agent.preferredAgent }
        return if (onItsChat || jarvisWorking) Presence.FOCUSED else Presence.IDLE
    }

    Column(Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center
            ) { Icon(Icons.Outlined.Groups, null, tint = MaterialTheme.colorScheme.primary) }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(L.office.title, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Text(L.office.subtitle, fontSize = 12.5.sp, color = muted)
            }
            IconButton(onClick = onClose) { Icon(Icons.Outlined.Close, L.common.close) }
        }
        Spacer(Modifier.height(14.dp))

        // ----- floor or meet view -----
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(bottom = 10.dp)) {
            ViewChip(L.office.floorView, !meetView) { meetView = false }
            ViewChip(L.office.meetView, meetView) { meetView = true }
        }
        Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
            if (agents.isEmpty()) {
                Column(Modifier.padding(20.dp)) {
                    Text(L.office.emptyOffice, fontSize = 13.5.sp, lineHeight = 19.sp, color = muted)
                    Spacer(Modifier.height(12.dp))
                    FilledTonalButton(onClick = { RoleAgentStore.addCompany() }) {
                        Text(L.settings.roleAgents.addCompany, fontWeight = FontWeight.SemiBold)
                    }
                }
            } else if (meetView) {
                MeetTiles(
                    agents = if (session != null) participants else sortedAgents,
                    presenceOf = { presenceOf(it) },
                    speakerPhase = speakerPhase,
                    currentSpeakerId = session?.currentSpeakerId,
                    mutedIds = mutedAgents,
                    userListening = listening,
                    userLevel = if (listening) micLevel else 0f,
                    inMeeting = session != null,
                    userMuted = !listening,
                    onTapUser = { OfficeMeeting.interrupt() },
                    onTapAgent = { a -> if (meetingRunning) askTarget = a else onOpenChat(a) },
                    modifier = Modifier.fillMaxWidth()
                )
            } else {
                OfficeFloorCanvas(
                    agents = sortedAgents,
                    presence = sortedAgents.map { presenceOf(it) },
                    participantIds = session?.participantIds.orEmpty(),
                    meetingActive = session != null,
                    onTapAgent = { id ->
                        agents.firstOrNull { it.id == id }?.let { a ->
                            // in a meeting, tapping a desk asks that agent directly; otherwise it opens their chat
                            if (meetingRunning) askTarget = a else onOpenChat(a)
                        }
                    },
                    modifier = Modifier.fillMaxWidth().height(320.dp)
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Presence.values().forEach { p ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(9.dp).clip(CircleShape).background(presenceColor.getValue(p)))
                    Spacer(Modifier.width(5.dp))
                    Text(
                        when (p) {
                            Presence.OFFLINE -> L.office.stateOffline
                            Presence.IDLE -> L.office.stateIdle
                            Presence.FOCUSED -> L.office.stateFocused
                            Presence.SPEAKING -> L.office.stateSpeaking
                        },
                        fontSize = 11.5.sp, color = muted
                    )
                }
            }
        }

        // ----- meeting bar -----
        Spacer(Modifier.height(16.dp))
        when (val s = meetingState) {
            is OfficeMeeting.State.Running -> {
                Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(9.dp).clip(CircleShape).background(Color(0xFFE5484D)))
                            Spacer(Modifier.width(8.dp))
                            val speaker = participants.firstOrNull { it.id == s.session.currentSpeakerId }
                            Text(
                                if (speaker != null) L.office.speakingNow(speaker.displayName.ifBlank { speaker.name })
                                else "${L.office.meetingLive} · ${s.session.topic}",
                                fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f), maxLines = 2
                            )
                            TextButton(onClick = { OfficeMeeting.interrupt() }) { Text(L.office.interrupt) }
                            TextButton(onClick = { OfficeMeeting.endNow() }) { Text(L.office.endMeeting) }
                        }
                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    Modifier.size(9.dp).clip(CircleShape).background(
                                        if (listening) Color(0xFFE5484D) else muted
                                    )
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    L.office.micOn,
                                    fontSize = 12.5.sp, color = muted, maxLines = 1
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            OutlinedTextField(
                                value = interjection, onValueChange = { interjection = it },
                                placeholder = { Text(L.office.saySomething) },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(Modifier.width(8.dp))
                            FilledTonalButton(
                                onClick = { OfficeMeeting.say(interjection); interjection = "" },
                                enabled = interjection.isNotBlank()
                            ) {
                                Icon(Icons.Outlined.Send, null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(5.dp))
                                Text(L.common.send)
                            }
                        }
                        voiceHint?.let { hint ->
                            Spacer(Modifier.height(6.dp))
                            Text(hint, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
            is OfficeMeeting.State.Done -> {
                Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(L.office.minutes, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                            TextButton(onClick = { OfficeMeeting.dismiss() }) { Text(L.common.close) }
                        }
                        Text("${L.office.meeting}: ${s.session.topic}", fontSize = 12.5.sp, color = muted)
                        if (s.summary.isNotBlank()) {
                            Spacer(Modifier.height(8.dp))
                            Text(s.summary, fontSize = 13.5.sp, lineHeight = 19.sp)
                        }
                        if (s.decisions.isNotEmpty()) {
                            Spacer(Modifier.height(8.dp))
                            Text(L.office.decisions, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            s.decisions.forEach { Text("• $it", fontSize = 13.sp, lineHeight = 18.sp) }
                        }
                    }
                }
            }
            is OfficeMeeting.State.Idle -> {
                FilledTonalButton(onClick = { showStart = true }, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Outlined.Groups, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(L.office.startMeeting, fontWeight = FontWeight.SemiBold)
                }
                if (agents.count { it.enabled } < 2) {
                    Spacer(Modifier.height(6.dp))
                    Text(L.office.minAgents, fontSize = 12.sp, color = muted)
                }
            }
        }

        // ----- transcript -----
        val transcript = session?.transcript.orEmpty()
        if (transcript.isNotEmpty()) {
            Spacer(Modifier.height(16.dp))
            Text(L.office.transcript, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            transcript.takeLast(30).forEach { msg ->
                TranscriptRow(msg, isCurrentSpeaker = meetingRunning && msg.speakerId == session?.currentSpeakerId &&
                    msg == transcript.lastOrNull { it.speakerId == session?.currentSpeakerId })
                Spacer(Modifier.height(6.dp))
            }
        }

        // ----- the team -----
        Spacer(Modifier.height(16.dp))
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 8.dp)) {
            Text(L.office.team, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            if (!RoleAgentStore.hasCompany) {
                TextButton(onClick = { RoleAgentStore.addCompany() }) { Text(L.settings.roleAgents.addCompany) }
            }
        }
        if (agents.isEmpty()) {
            Text(L.office.noAgents, fontSize = 12.5.sp, lineHeight = 17.sp, color = muted)
        }
        sortedAgents.groupBy { it.department.ifBlank { it.division } }.forEach { (dept, members) ->
        if (dept.isNotBlank()) {
            Text(dept, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = muted, modifier = Modifier.padding(bottom = 6.dp))
        }
        members.forEach { a ->
            val p = presenceOf(a)
            Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(start = 12.dp, end = 8.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(38.dp).clip(CircleShape).background(agentColor(a)),
                        contentAlignment = Alignment.Center
                    ) { Text(initialsOf(a), color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold) }
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(a.displayName.ifBlank { L.common.untitled }, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        val deptLine = listOf(a.division, a.department).filter { it.isNotBlank() }.joinToString(" · ")
                        if (deptLine.isNotBlank()) {
                            Text(deptLine, fontSize = 11.sp, color = muted, maxLines = 1)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(8.dp).clip(CircleShape).background(presenceColor.getValue(p)))
                            Spacer(Modifier.width(5.dp))
                            Text(
                                when (p) {
                                    Presence.OFFLINE -> L.office.stateOffline
                                    Presence.IDLE -> L.office.stateIdle
                                    Presence.FOCUSED -> L.office.stateFocused
                                    Presence.SPEAKING -> L.office.stateSpeaking
                                },
                                fontSize = 11.5.sp, color = muted
                            )
                        }
                    }
                    IconButton(onClick = {
                        mutedAgents = if (a.id in mutedAgents) mutedAgents - a.id else mutedAgents + a.id
                    }) {
                        val isMuted = a.id in mutedAgents
                        Icon(
                            if (isMuted) Icons.Outlined.MicOff else Icons.Outlined.Mic,
                            contentDescription = null,
                            tint = if (isMuted) MaterialTheme.colorScheme.error else muted,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    FilledTonalButton(
                        onClick = { onOpenChat(a) },
                        enabled = a.enabled && !meetingRunning,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Icon(Icons.Outlined.ChatBubbleOutline, null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(5.dp))
                        Text(L.settings.roleAgents.startChat, fontSize = 13.sp)
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            }
        }

        // ----- task board -----
        if (taskBoard.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text(L.office.tasks, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(bottom = 8.dp))
            taskBoard.forEach { t ->
                val assignee = agents.firstOrNull { it.id == t.assigneeId }
                Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = t.status == "done",
                            onCheckedChange = { OfficeTasks.setDone(t.id, it) },
                            enabled = t.status != "working"
                        )
                        Column(Modifier.weight(1f)) {
                            Text(
                                t.title, fontSize = 13.5.sp, lineHeight = 18.sp,
                                color = if (t.status == "done") muted else MaterialTheme.colorScheme.onSurface
                            )
                            if (assignee != null) {
                                Text(
                                    assignee.displayName.ifBlank { assignee.name },
                                    fontSize = 11.5.sp, color = muted, maxLines = 1
                                )
                            }
                            when (t.status) {
                                "working" -> Text(
                                    L.office.taskWorking, fontSize = 11.5.sp,
                                    color = presenceColor.getValue(Presence.SPEAKING)
                                )
                                "failed" -> Text(
                                    L.office.taskFailed, fontSize = 11.5.sp,
                                    color = MaterialTheme.colorScheme.error
                                )
                                "done" -> if (t.result.isNotBlank()) {
                                    Text(t.result, fontSize = 12.sp, lineHeight = 16.sp, color = muted, maxLines = 3)
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
            }
        }
        Spacer(Modifier.height(24.dp))
    }

    if (showStart) {
        StartMeetingDialog(
            enabled = agents.filter { it.enabled },
            onDismiss = { showStart = false },
            onStart = { topic, chosen ->
                OfficeMeeting.start(scope, vm, topic, chosen)
                showStart = false
            }
        )
    }

    askTarget?.let { target ->
        AskAgentDialog(
            agent = target,
            onDismiss = { askTarget = null },
            onAsk = { text ->
                OfficeMeeting.sayTo(target.id, text)
                askTarget = null
            }
        )
    }
}

@Composable
private fun AskAgentDialog(agent: RoleAgent, onDismiss: () -> Unit, onAsk: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.fillMaxWidth(0.94f).widthIn(max = 560.dp),
        title = {
            Text(
                L.office.askTitle(agent.displayName.ifBlank { agent.name.ifBlank { L.common.untitled } }),
                fontWeight = FontWeight.SemiBold
            )
        },
        text = {
            Column {
                Text(L.office.askHint, fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = text, onValueChange = { text = it },
                    placeholder = { Text(L.office.askHint) },
                    minLines = 2, maxLines = 6,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(enabled = text.isNotBlank(), onClick = { onAsk(text) }) { Text(L.common.send) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(L.common.cancel) } }
    )
}

@Composable
private fun ViewChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val c = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    Text(
        label, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = c,
        modifier = Modifier.clip(RoundedCornerShape(50)).background(c.copy(alpha = if (selected) 0.16f else 0.08f))
            .border(1.dp, c.copy(alpha = 0.4f), RoundedCornerShape(50))
            .clickable { onClick() }.padding(horizontal = 14.dp, vertical = 7.dp)
    )
}

/** Google-Meet-style tile grid: your tile first, then every agent; the current speaker is ringed green. */
@Composable
private fun MeetTiles(
    agents: List<RoleAgent>,
    presenceOf: (RoleAgent) -> Presence,
    speakerPhase: String,
    currentSpeakerId: String?,
    mutedIds: Set<String>,
    userListening: Boolean,
    userLevel: Float = 0f,
    inMeeting: Boolean = false,
    userMuted: Boolean = false,
    onTapUser: () -> Unit = {},
    onTapAgent: (RoleAgent) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        (listOf<RoleAgent?>(null) + agents).chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEach { agent ->
                    if (agent == null) {
                        MeetTile(
                            name = L.office.you, initials = null,
                            color = MaterialTheme.colorScheme.primary,
                            speaking = userListening && !userMuted, thinking = false, muted = userMuted, isUser = true,
                            level = userLevel,
                            onTap = onTapUser, modifier = Modifier.weight(1f)
                        )
                    } else {
                        // In a meeting only the speaking agent's mic is live; everyone else listens.
                        val effectiveMuted = if (inMeeting) {
                            agent.id != currentSpeakerId || speakerPhase != "speaking" || agent.id in mutedIds
                        } else {
                            agent.id in mutedIds
                        }
                        MeetTile(
                            name = agent.displayName.ifBlank { agent.name },
                            initials = initialsOf(agent),
                            color = agentColor(agent),
                            speaking = presenceOf(agent) == Presence.SPEAKING,
                            thinking = currentSpeakerId == agent.id && speakerPhase == "thinking",
                            muted = effectiveMuted, isUser = false,
                            onTap = { onTapAgent(agent) }, modifier = Modifier.weight(1f)
                        )
                    }
                }
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun MeetTile(
    name: String,
    initials: String?,
    color: Color,
    speaking: Boolean,
    thinking: Boolean,
    muted: Boolean,
    isUser: Boolean,
    level: Float = 0f,
    onTap: () -> Unit,
    modifier: Modifier = Modifier
) {
    val borderColor = when {
        speaking -> Color(0xFF34C759)
        thinking -> MaterialTheme.colorScheme.primary
        else -> null
    }
    Surface(
        onClick = onTap,
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = borderColor?.let { androidx.compose.foundation.BorderStroke(2.dp, it) },
        modifier = modifier.aspectRatio(1.35f)
    ) {
        Box(Modifier.fillMaxSize()) {
            Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.size((54f + level * 36f).dp).clip(CircleShape).background(color), contentAlignment = Alignment.Center) {
                    if (isUser) {
                        Icon(Icons.Outlined.Person, null, tint = Color.White, modifier = Modifier.size(28.dp))
                    } else {
                        Text(initials ?: "?", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    }
                }
                if (thinking) {
                    Spacer(Modifier.height(4.dp))
                    Text(L.office.thinking, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Row(
                Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(name, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, modifier = Modifier.weight(1f))
                Icon(
                    if (muted) Icons.Outlined.MicOff else Icons.Outlined.Mic,
                    contentDescription = null,
                    tint = if (muted) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@Composable
private fun TranscriptRow(msg: OfficeMeeting.Msg, isCurrentSpeaker: Boolean) {
    val align = if (msg.isUser) Alignment.End else Alignment.Start
    Column(Modifier.fillMaxWidth(), horizontalAlignment = align) {
        Surface(
            shape = RoundedCornerShape(
                topStart = 12.dp, topEnd = 12.dp,
                bottomStart = if (msg.isUser) 12.dp else 2.dp,
                bottomEnd = if (msg.isUser) 2.dp else 12.dp
            ),
            color = if (msg.isUser) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                else MaterialTheme.colorScheme.surfaceContainerLow,
            border = if (isCurrentSpeaker) androidx.compose.foundation.BorderStroke(1.5.dp, presenceColor.getValue(Presence.SPEAKING)) else null,
            modifier = Modifier.fillMaxWidth(0.88f)
        ) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                Text(
                    if (msg.isUser) L.office.you else msg.speakerName,
                    fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(msg.text, fontSize = 13.5.sp, lineHeight = 18.sp)
            }
        }
    }
}

@Composable
private fun StartMeetingDialog(
    enabled: List<RoleAgent>,
    onDismiss: () -> Unit,
    onStart: (String, List<RoleAgent>) -> Unit
) {
    var topic by remember { mutableStateOf("") }
    var chosen by remember { mutableStateOf(enabled.map { it.id }.toSet()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.fillMaxWidth(0.94f).widthIn(max = 560.dp),
        title = { Text(L.office.startMeeting, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = topic, onValueChange = { topic = it },
                    label = { Text(L.office.topic) }, placeholder = { Text(L.office.topicHint) },
                    singleLine = true, modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(12.dp))
                Text(L.office.participants, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                if (enabled.size < 2) {
                    Text(L.office.minAgents, fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                enabled.forEach { a ->
                    val picked = a.id in chosen
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                            .selectable(selected = picked, onClick = {
                                chosen = if (picked) chosen - a.id else chosen + a.id
                            }).padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(checked = picked, onCheckedChange = {
                            chosen = if (it) chosen + a.id else chosen - a.id
                        })
                        Column(Modifier.weight(1f)) {
                            Text(a.displayName.ifBlank { L.common.untitled }, fontSize = 14.sp, maxLines = 1)
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = topic.isNotBlank() && chosen.size >= 2,
                onClick = { onStart(topic, enabled.filter { it.id in chosen }) }
            ) { Text(L.office.startMeeting) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(L.common.cancel) } }
    )
}

// ------------------------------------------------------------------ the isometric floor

private class IsoLayout(w: Float, h: Float) {
    val tw: Float = minOf(w * 0.155f, h * 0.27f)
    val th: Float = tw / 2f
    private val cx = w / 2f
    private val topY = h * 0.06f

    /** Grid (gx, gy) → screen point. */
    fun p(gx: Float, gy: Float): Offset = Offset(cx + (gx - gy) * tw / 2f, topY + (gx + gy) * th / 2f)

    /** Desk centre (grid coords) for agent index i: back row first, then the front row. */
    fun deskOf(i: Int): Pair<Float, Float> {
        val gx = 1.1f + (i % 4) * 1.55f
        val gy = if (i < 4) 0.8f else 4.2f
        return gx to gy
    }

    /** Meeting chair (grid coords) for participant index k, around the table at (3.5, 2.5). */
    fun chairOf(k: Int): Pair<Float, Float> {
        val theta = k * (Math.PI / 4.0)
        return (3.5f + (cos(theta) * 1.85f).toFloat()) to (2.5f + (sin(theta) * 1.05f).toFloat())
    }

    fun agentAtDesk(i: Int): Offset {
        val (gx, gy) = deskOf(i)
        return p(gx, gy - 0.55f)
    }

    fun agentAtChair(k: Int): Offset {
        val (gx, gy) = chairOf(k)
        return p(gx, gy)
    }
}

@Composable
private fun OfficeFloorCanvas(
    agents: List<RoleAgent>,
    presence: List<Presence>,
    participantIds: List<String>,
    meetingActive: Boolean,
    onTapAgent: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val textMeasurer = rememberTextMeasurer()
    val floorColor = MaterialTheme.colorScheme.surfaceContainer
    val lineColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f)
    val deskTop = MaterialTheme.colorScheme.surfaceContainerHighest
    val deskFront = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.16f)
    val tableTop = Color(0xFFB08968).copy(alpha = 0.85f)
    val labelColor = MaterialTheme.colorScheme.onSurface
    val mutedLabel = MaterialTheme.colorScheme.onSurfaceVariant
    val orgLine = MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)

    // 0 = at desk, 1 = at the meeting table (animated per agent)
    val moves = remember(agents.map { it.id }) { agents.map { Animatable(0f) } }
    LaunchedEffect(meetingActive, participantIds) {
        agents.forEachIndexed { i, a ->
            val target = if (meetingActive && a.id in participantIds) 1f else 0f
            launch { moves[i].animateTo(target, tween(750)) }
        }
    }
    val bob = rememberInfiniteTransition(label = "bob")
    val bobPhase by bob.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(650, easing = LinearEasing), RepeatMode.Reverse),
        label = "bobPhase"
    )

    var size by remember { mutableStateOf(Size.Zero) }
    Canvas(
        modifier = modifier
            .onSizeChanged { size = Size(it.width.toFloat(), it.height.toFloat()) }
            .pointerInput(agents, participantIds) {
                detectTapGestures { tap ->
                    if (size.width > 0f) {
                        val layout = IsoLayout(size.width, size.height)
                        var bestId: String? = null
                        var bestDist = Float.MAX_VALUE
                        agents.forEachIndexed { i, a ->
                            val desk = layout.agentAtDesk(i)
                            val chairIdx = participantIds.indexOf(a.id)
                            val chair = if (chairIdx >= 0) layout.agentAtChair(chairIdx) else desk
                            val c = Offset(
                                desk.x + (chair.x - desk.x) * moves[i].value,
                                desk.y + (chair.y - desk.y) * moves[i].value
                            )
                            val d = (tap - c).getDistance()
                            if (d < layout.tw * 0.5f && d < bestDist) { bestDist = d; bestId = a.id }
                        }
                        bestId?.let(onTapAgent)
                    }
                }
            }
    ) {
        val layout = IsoLayout(this.size.width, this.size.height)

        // floor diamond (gx 0..7, gy 0..5)
        val floor = Path().apply {
            val a = layout.p(0f, 0f); val b = layout.p(7f, 0f); val c = layout.p(7f, 5f); val d = layout.p(0f, 5f)
            moveTo(a.x, a.y); lineTo(b.x, b.y); lineTo(c.x, c.y); lineTo(d.x, d.y); close()
        }
        drawPath(floor, floorColor)
        // grid lines
        for (gx in 0..7) {
            val a = layout.p(gx.toFloat(), 0f); val b = layout.p(gx.toFloat(), 5f)
            drawLine(lineColor, a, b, strokeWidth = 1f)
        }
        for (gy in 0..5) {
            val a = layout.p(0f, gy.toFloat()); val b = layout.p(7f, gy.toFloat())
            drawLine(lineColor, a, b, strokeWidth = 1f)
        }

        // meeting table (gx 2.3..4.7, gy 1.9..3.1)
        drawIsoBox(layout, 2.3f, 1.9f, 2.4f, 1.2f, tableTop, deskFront, heightPx = layout.th * 0.5f)

        // desks + agents, back to front
        data class DrawItem(val depth: Float, val index: Int)
        val items = agents.indices.map { i ->
            val desk = layout.agentAtDesk(i)
            val chairIdx = participantIds.indexOf(agents[i].id)
            val chair = if (meetingActive && chairIdx >= 0) layout.agentAtChair(chairIdx) else desk
            val pos = Offset(
                desk.x + (chair.x - desk.x) * moves[i].value,
                desk.y + (chair.y - desk.y) * moves[i].value
            )
            DrawItem(pos.y, i) to pos
        }.sortedBy { it.first.depth }

        // reporting lines: each agent linked to the desk of the manager it reports to
        val posById = items.associate { agents[it.first.index].id to it.second }
        items.forEach { (item, pos) ->
            val managerId = agents[item.index].reportsToId
            if (managerId != null) {
                posById[managerId]?.let { mp -> drawLine(orgLine, pos, mp, strokeWidth = layout.tw * 0.035f) }
            }
        }

        items.forEach { (item, pos) ->
            val i = item.index
            val agent = agents[i]
            val atDesk = moves[i].value < 0.5f
            if (atDesk) {
                val (gx, gy) = layout.deskOf(i)
                drawIsoBox(layout, gx - 0.62f, gy - 0.12f, 1.25f, 0.75f, deskTop, deskFront, heightPx = layout.th * 0.42f)
                // monitor on the desk's back edge
                val m1 = layout.p(gx - 0.35f, gy - 0.05f); val m2 = layout.p(gx + 0.35f, gy - 0.05f)
                drawLine(presenceColor.getValue(presence[i]), m1, Offset(m2.x, m1.y - layout.th * 0.45f), strokeWidth = layout.tw * 0.06f)
                drawLine(presenceColor.getValue(presence[i]), m2, Offset(m2.x, m1.y - layout.th * 0.45f), strokeWidth = layout.tw * 0.06f)
                drawLine(presenceColor.getValue(presence[i]), Offset(m1.x, m1.y - layout.th * 0.45f), Offset(m2.x, m1.y - layout.th * 0.45f), strokeWidth = layout.tw * 0.06f)
            }
            drawAgent(
                center = pos,
                agent = agent,
                state = presence[i],
                bob = if (presence[i] == Presence.FOCUSED || presence[i] == Presence.SPEAKING) bobPhase * layout.th * 0.14f else 0f,
                speaking = presence[i] == Presence.SPEAKING,
                radius = layout.tw * 0.19f,
                textMeasurer = textMeasurer,
                labelColor = labelColor,
                mutedLabel = mutedLabel
            )
        }
    }
}

private fun DrawScope.drawIsoBox(layout: IsoLayout, gx: Float, gy: Float, w: Float, d: Float, top: Color, front: Color, heightPx: Float) {
    val a = layout.p(gx, gy); val b = layout.p(gx + w, gy); val c = layout.p(gx + w, gy + d); val e = layout.p(gx, gy + d)
    val drop = Offset(0f, heightPx)
    // front faces (south-west and south-east)
    drawPath(Path().apply {
        moveTo(e.x, e.y); lineTo(c.x, c.y); lineTo(c.x + drop.x, c.y + drop.y); lineTo(e.x + drop.x, e.y + drop.y); close()
    }, front)
    drawPath(Path().apply {
        moveTo(b.x, b.y); lineTo(c.x, c.y); lineTo(c.x + drop.x, c.y + drop.y); lineTo(b.x + drop.x, b.y + drop.y); close()
    }, front.copy(alpha = front.alpha * 0.75f))
    // top
    drawPath(Path().apply {
        moveTo(a.x, a.y); lineTo(b.x, b.y); lineTo(c.x, c.y); lineTo(e.x, e.y); close()
    }, top)
}

private fun DrawScope.drawAgent(
    center: Offset,
    agent: RoleAgent,
    state: Presence,
    bob: Float,
    speaking: Boolean,
    radius: Float,
    textMeasurer: androidx.compose.ui.text.TextMeasurer,
    labelColor: Color,
    mutedLabel: Color
) {
    val c = Offset(center.x, center.y - bob)
    // shadow
    drawOval(
        color = labelColor.copy(alpha = 0.14f),
        topLeft = Offset(center.x - radius * 0.8f, center.y + radius * 0.55f),
        size = Size(radius * 1.6f, radius * 0.55f)
    )
    if (speaking) {
        drawCircle(presenceColor.getValue(Presence.SPEAKING).copy(alpha = 0.35f), radius * 1.45f, c, style = androidx.compose.ui.graphics.drawscope.Stroke(width = radius * 0.16f))
    }
    // body
    drawCircle(agentColor(agent), radius, c)
    // initials
    val initLayout = textMeasurer.measure(
        initialsOf(agent),
        TextStyle(color = Color.White, fontSize = (radius * 0.85f / 1.6f).sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
    )
    drawText(initLayout, topLeft = Offset(c.x - initLayout.size.width / 2f, c.y - initLayout.size.height / 2f))
    // status dot
    val dotR = radius * 0.34f
    val dotC = Offset(c.x + radius * 0.78f, c.y - radius * 0.78f)
    drawCircle(Color.White, dotR * 1.35f, dotC)
    drawCircle(presenceColor.getValue(state), dotR, dotC)
    // name label
    val name = agent.name.ifBlank { agent.role.ifBlank { "Agent" } }
    val nameLayout = textMeasurer.measure(
        name,
        TextStyle(color = if (state == Presence.OFFLINE) mutedLabel else labelColor, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
    )
    drawText(nameLayout, topLeft = Offset(c.x - nameLayout.size.width / 2f, c.y + radius * 1.15f))
}
