package ai.antigem.ui.kiro

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.agent.kiro.KiroChatBackend
import ai.antigem.data.agent.kiro.KiroPending
import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.str
import ai.antigem.domain.model.AgentKind
import ai.antigem.i18n.L
import ai.antigem.ui.agents.AgentSheetHeader
import ai.antigem.ui.agents.ApprovalChoice
import ai.antigem.ui.agents.ApprovalItem
import ai.antigem.ui.claude.ControlChip
import ai.antigem.ui.components.KiroAccent
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Kiro's permission requests as approval-panel items. The ACP request names its own options ("Allow once", "Always
 * allow", "Reject"), so the buttons carry Kiro's words; [KiroChatBackend.approve] picks the matching option.
 */
fun kiroApprovalItems(pending: List<KiroPending>, backend: KiroChatBackend): List<ApprovalItem> = pending.map { p ->
    val tool = p.params.o("toolCall")
    val kind = tool?.str("kind")
    val target = tool?.a("locations")?.firstOrNull().let { (it as? JsonObject)?.str("path") }
    val raw = tool?.get("rawInput")
    val preview = when (raw) {
        is JsonObject -> raw.str("command") ?: raw.str("path") ?: raw.toString()
        is JsonPrimitive -> raw.contentOrNull
        null -> null
        else -> raw.toString()
    }
    val allowOnce = p.options.firstOrNull { it.isAllow && !it.isAlways } ?: p.options.firstOrNull { it.isAllow }
    val always = p.options.filter { it.isAllow && it.isAlways }
    ApprovalItem(
        key = p.key,
        agent = AgentKind.KIRO,
        icon = when (kind?.lowercase()) {
            "execute" -> Icons.Outlined.Terminal
            "edit", "delete", "move" -> Icons.Outlined.EditNote
            else -> Icons.Outlined.Shield
        },
        title = p.title ?: L.common.runACommand,
        subtitle = tool?.str("title") ?: kind,
        target = target,
        preview = preview?.takeIf { it.isNotBlank() && it != p.title }?.let { if (kind == "execute") "$ $it" else it },
        reason = p.params.str("reason"),
        primary = ApprovalChoice(allowOnce?.name ?: L.common.allow) { backend.approve(p.key) },
        always = always.map { o -> ApprovalChoice(o.name) { backend.approve(p.key, always = true) } },
        denyPlaceholder = L.kiro.chatUi.tellKiroWhatToDoInstead,
        onDeny = { backend.deny(p.key, it) }
    )
}

/** Kiro's retry notice and shortcuts above the input: the model picker and the prompts. */
@Composable
fun KiroControlsStrip(backend: KiroChatBackend, onOpenModelPicker: () -> Unit) {
    val notice by backend.notice.collectAsState()
    val running by backend.isStreaming.collectAsState()
    val models by backend.availableModels.collectAsState()
    val selected by backend.selectedModelId.collectAsState()
    val modelName = models.find { it.id == selected }?.displayName ?: selected.takeIf { it.isNotBlank() }
    // 4dp like the other agents' rows: the input area keeps its height when switching agents
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp)) {
        notice?.let { text ->
            Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                if (running) CircularProgressIndicator(Modifier.size(11.dp), strokeWidth = 1.5.dp, color = KiroAccent)
                else Icon(Icons.Outlined.Info, null, tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f), modifier = Modifier.size(13.dp))
                Spacer(Modifier.width(6.dp))
                Text(text, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            ControlChip(
                text = modelName ?: L.common.models,
                icon = Icons.Outlined.Info,
                color = KiroAccent,
                highlighted = false,
                onClick = onOpenModelPicker
            )
            ai.antigem.ui.chat.PromptsChip()
        }
    }
}

/** Kiro's model picker: the models Kiro listed in a session (the bridge opens a scratch one when there is no chat). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KiroModelSheet(backend: KiroChatBackend, onOpenSettings: () -> Unit, onDismiss: () -> Unit) {
    val models by backend.availableModels.collectAsState()
    val selected by backend.selectedModelId.collectAsState()
    val refreshing by backend.isRefreshingModels.collectAsState()
    val error by backend.modelsError.collectAsState()
    LaunchedEffect(Unit) { backend.refreshModels() }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.background,
        tonalElevation = 0.dp,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp).padding(bottom = 16.dp).navigationBarsPadding()) {
            AgentSheetHeader(
                AgentKind.KIRO,
                title = L.common.selectModel,
                detail = if (models.isNotEmpty()) "${models.size} models" else null,
                refreshing = refreshing,
                onRefresh = { backend.refreshModels() }
            )
            Spacer(Modifier.height(10.dp))
            error?.let { Text(it, fontSize = 12.5.sp, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(vertical = 6.dp)) }
            if (models.isEmpty()) {
                Text(
                    L.kiro.chatUi.modelsAppearWhenAChatStarts,
                    fontSize = 12.5.sp,
                    lineHeight = 17.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                )
            } else LazyColumn(Modifier.fillMaxWidth().heightIn(max = 520.dp)) {
                items(models, key = { it.id }) { m ->
                    val isOn = m.id == selected
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = if (isOn) KiroAccent.copy(alpha = 0.1f) else MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, if (isOn) KiroAccent.copy(alpha = 0.6f) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
                        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp).clip(RoundedCornerShape(14.dp)).selectable(selected = isOn, role = Role.RadioButton) {
                            backend.selectModel(m.id)
                            onDismiss()
                        }
                    ) {
                        Row(Modifier.padding(horizontal = 14.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(m.displayName, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (m.description.isNotBlank()) Text(
                                    m.description, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f), maxLines = 2, overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (isOn) Icon(Icons.Outlined.Check, null, tint = KiroAccent, modifier = Modifier.size(20.dp))
                        }
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            TextButton(onClick = { onDismiss(); onOpenSettings() }) {
                Icon(Icons.Outlined.Settings, null, Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(L.kiro.chatUi.kiroAccountAndSettings)
            }
        }
    }
}
