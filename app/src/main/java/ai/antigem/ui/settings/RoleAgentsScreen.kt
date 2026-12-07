package ai.antigem.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import ai.antigem.data.office.RoleAgentBuilder
import ai.antigem.data.office.RoleAgentStore
import ai.antigem.data.skills.AgentSkillDto
import ai.antigem.data.skills.AgentSkillsClient
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.RoleAgent
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.components.mergedIntoRow
import ai.antigem.ui.components.toggleRowSemantics
import ai.antigem.i18n.L
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private fun kindLabel(kind: AgentKind): String = when (kind) {
    AgentKind.AGY -> L.common.antigravity
    AgentKind.CLAUDE -> L.common.claudeCode
    AgentKind.OPENCODE -> "OpenCode"
    AgentKind.CODEX -> L.common.codex
    AgentKind.LOCAL -> L.common.onDevice
}

/** The row on Settings → Agents that opens [RoleAgentsScreen]. */
@Composable
fun RoleAgentsEntryRow(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val agents by RoleAgentStore.agents.collectAsState()
    Surface(
        onClick = onClick,
        shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier.fillMaxWidth()
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(40.dp).clip(androidx.compose.foundation.shape.RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center
            ) { Icon(Icons.Outlined.Groups, null, tint = MaterialTheme.colorScheme.primary) }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(L.settings.roleAgents.roleAgents, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    if (agents.isEmpty()) L.settings.roleAgents.noneYet else L.settings.roleAgents.agentCount(agents.size),
                    fontSize = 12.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * Settings → Agents → Role agents: the user's own agents, each with a name and role, its own instructions and
 * skills, running on a chosen backend. A tap on "Chat" starts a fresh chat in that role (the instructions go
 * hidden in front of its first message); presets add a ready-made starting point.
 */
@Composable
fun RoleAgentsScreen(onStartChat: (RoleAgent) -> Unit = {}) {
    val agents by RoleAgentStore.agents.collectAsState()
    var editing by remember { mutableStateOf<RoleAgent?>(null) }
    var showAi by remember { mutableStateOf(false) }
    val builderState by RoleAgentBuilder.state.collectAsState()
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    // AI finished designing an agent: open it in the editor, prefilled, to review before saving.
    LaunchedEffect(builderState) {
        val s = builderState
        if (s is RoleAgentBuilder.State.Done) {
            editing = s.agent
            showAi = false
            RoleAgentBuilder.reset()
        }
    }

    Column(Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(16.dp)) {
        Text(L.settings.roleAgents.intro, fontSize = 12.5.sp, lineHeight = 17.sp, color = muted)
        Spacer(Modifier.height(14.dp))

        // ----- create with AI -----
        Surface(
            onClick = { showAi = true },
            shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.10f),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(40.dp).clip(androidx.compose.foundation.shape.RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center
                ) { Icon(Icons.Outlined.AutoAwesome, null, tint = MaterialTheme.colorScheme.primary) }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(L.settings.roleAgents.aiCreateTitle, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text(L.settings.roleAgents.aiCreateHint, fontSize = 12.5.sp, lineHeight = 17.sp, color = muted)
                }
            }
        }
        Spacer(Modifier.height(16.dp))

        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(L.settings.roleAgents.yourRoleAgents, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
            FilledTonalButton(onClick = { editing = RoleAgent() }) {
                Icon(Icons.Outlined.Add, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(L.common.add)
            }
        }
        Spacer(Modifier.height(10.dp))
        if (agents.isEmpty()) {
            Text(L.settings.roleAgents.noAgents, fontSize = 12.5.sp, color = muted, modifier = Modifier.padding(vertical = 8.dp))
        }
        agents.forEach { a ->
            RoleAgentCard(
                agent = a,
                onClick = { editing = a },
                onToggle = { RoleAgentStore.upsert(a.copy(enabled = it)) },
                onChat = { onStartChat(a) }
            )
            Spacer(Modifier.height(8.dp))
        }

        Spacer(Modifier.height(14.dp))
        Text(L.settings.roleAgents.presets, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        Text(L.settings.roleAgents.presetsHint, fontSize = 12.sp, color = muted)
        Spacer(Modifier.height(10.dp))
        RoleAgentStore.presets.forEach { p ->
            PresetRow(p, onAdd = { editing = RoleAgentStore.presetCopy(p) })
            Spacer(Modifier.height(8.dp))
        }

        // ----- the company (Hermes3D roster) -----
        Spacer(Modifier.height(10.dp))
        Text(L.settings.roleAgents.companyTitle, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        Text(L.settings.roleAgents.companyHint, fontSize = 12.sp, color = muted)
        Spacer(Modifier.height(10.dp))
        if (RoleAgentStore.hasCompany) {
            Text(L.settings.roleAgents.companyAdded, fontSize = 12.5.sp, color = muted)
        } else {
            Surface(
                onClick = { RoleAgentStore.addCompany() },
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(L.settings.roleAgents.addCompany, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            RoleAgentStore.companyPresets.forEach { RoleChip(it.name) }
                        }
                    }
                    Icon(Icons.Outlined.Add, null, tint = MaterialTheme.colorScheme.primary)
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }

    editing?.let { e ->
        RoleAgentEditor(
            entry = e,
            isNew = agents.none { it.id == e.id },
            onSave = { RoleAgentStore.upsert(it); editing = null },
            onDelete = { RoleAgentStore.delete(e.id); editing = null },
            onDismiss = { editing = null }
        )
    }

    if (showAi) {
        AiCreateRoleAgentDialog(onDismiss = { showAi = false })
    }
}

/**
 * "Describe it, AI designs it": the user writes what kind of agent they want (any language); RoleAgentBuilder
 * has a strong enabled model design the whole role agent in the background, and the result lands prefilled in
 * the editor (see RoleAgentsScreen).
 */
@Composable
private fun AiCreateRoleAgentDialog(onDismiss: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val builderState by RoleAgentBuilder.state.collectAsState()
    var description by remember { mutableStateOf("") }
    val working = builderState is RoleAgentBuilder.State.Working
    val failed = builderState is RoleAgentBuilder.State.Failed
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    AlertDialog(
        onDismissRequest = {
            if (working) RoleAgentBuilder.cancel()
            onDismiss()
        },
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.fillMaxWidth(0.94f).widthIn(max = 560.dp),
        title = { Text(L.settings.roleAgents.aiDialogTitle, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (working) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text(L.settings.roleAgents.aiWorking, fontSize = 13.5.sp, lineHeight = 18.sp)
                    }
                } else {
                    Text(L.settings.roleAgents.aiDialogHint, fontSize = 12.5.sp, lineHeight = 17.sp, color = muted)
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = description, onValueChange = { description = it },
                        label = { Text(L.settings.roleAgents.aiDescription) },
                        minLines = 3, maxLines = 8,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (failed) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            L.settings.roleAgents.aiFailed,
                            fontSize = 12.5.sp, color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (working) {
                TextButton(onClick = { RoleAgentBuilder.cancel(); onDismiss() }) { Text(L.common.cancel) }
            } else {
                Button(
                    enabled = description.isNotBlank(),
                    onClick = {
                        val vm = ai.antigem.ui.chat.ChatViewModelHolder.get(context.applicationContext as android.app.Application)
                        RoleAgentBuilder.start(scope, description, vm)
                    }
                ) {
                    Icon(Icons.Outlined.AutoAwesome, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(L.settings.roleAgents.aiGenerate)
                }
            }
        },
        dismissButton = {
            if (!working) TextButton(onClick = onDismiss) { Text(L.common.cancel) }
        }
    )
}

@Composable
private fun RoleChip(label: String) {
    val c = MaterialTheme.colorScheme.primary
    Text(
        label, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold, color = c,
        maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = Modifier.clip(androidx.compose.foundation.shape.RoundedCornerShape(6.dp)).background(c.copy(alpha = 0.13f)).padding(horizontal = 6.dp, vertical = 2.dp)
    )
}

@Composable
private fun ReportsChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val c = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    Text(
        label, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = c,
        maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = Modifier.clip(RoundedCornerShape(50)).background(c.copy(alpha = if (selected) 0.16f else 0.08f))
            .border(1.dp, c.copy(alpha = 0.4f), RoundedCornerShape(50))
            .clickable { onClick() }.padding(horizontal = 12.dp, vertical = 6.dp)
    )
}

@Composable
private fun RoleAgentCard(agent: RoleAgent, onClick: () -> Unit, onToggle: (Boolean) -> Unit, onChat: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(Modifier.padding(start = 14.dp, end = 8.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    agent.displayName.ifBlank { L.common.untitled },
                    fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                val deptLine = listOf(agent.division, agent.department).filter { it.isNotBlank() }.joinToString(" · ")
                if (deptLine.isNotBlank()) {
                    Text(deptLine, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    RoleChip(agent.preferredAgent?.let { kindLabel(it) } ?: L.settings.roleAgents.anyAgent)
                    if (agent.skillIds.isNotEmpty()) RoleChip(L.settings.roleAgents.skillsCount(agent.skillIds.size))
                }
            }
            FilledTonalButton(onClick = onChat, enabled = agent.enabled, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) {
                Text(L.settings.roleAgents.startChat, fontSize = 13.sp)
            }
            Spacer(Modifier.width(8.dp))
            Switch(checked = agent.enabled, onCheckedChange = onToggle)
        }
    }
}

@Composable
private fun PresetRow(preset: RoleAgent, onAdd: () -> Unit) {
    Surface(
        onClick = onAdd,
        shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(Modifier.padding(start = 14.dp, end = 8.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(preset.displayName, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    preset.preferredAgent?.let { RoleChip(kindLabel(it)) }
                }
            }
            Icon(Icons.Outlined.Add, null, tint = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun RoleAgentEditor(
    entry: RoleAgent,
    isNew: Boolean,
    onSave: (RoleAgent) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit
) {
    var name by remember { mutableStateOf(entry.name) }
    var role by remember { mutableStateOf(entry.role) }
    var instructions by remember { mutableStateOf(entry.instructions) }
    var division by remember { mutableStateOf(entry.division) }
    var department by remember { mutableStateOf(entry.department) }
    var voiceName by remember { mutableStateOf(entry.voiceName) }
    var reportsToId by remember { mutableStateOf(entry.reportsToId) }
    val allAgents by RoleAgentStore.agents.collectAsState()
    var preferred by remember { mutableStateOf(entry.preferredAgent) }
    var enabled by remember { mutableStateOf(entry.enabled) }
    var pickedSkills by remember { mutableStateOf(entry.skillIds.toSet()) }
    var confirmDelete by remember { mutableStateOf(false) }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    // The picked backend's skill folders (its own list; the role only decides which of them it works with).
    var skills by remember { mutableStateOf<List<AgentSkillDto>?>(null) }
    var skillsLoading by remember { mutableStateOf(false) }
    LaunchedEffect(preferred) {
        val kind = preferred
        skills = null
        if (kind != null) {
            skillsLoading = true
            val loaded = withContext(Dispatchers.IO) { AgentSkillsClient.list(kind) }
            skills = loaded.getOrNull()?.skills ?: emptyList()
            // keep only skills that still exist on this backend
            val ids = skills.orEmpty().map { it.id }.toSet()
            pickedSkills = pickedSkills.filter { it in ids }.toSet()
            skillsLoading = false
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.fillMaxWidth(0.94f).widthIn(max = 560.dp),
        title = { Text(if (isNew) L.settings.roleAgents.newRoleAgent else L.settings.roleAgents.editRoleAgent, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = name, onValueChange = { name = it }, singleLine = true,
                    label = { Text(L.settings.roleAgents.name) }, placeholder = { Text(L.settings.roleAgents.nameHint) },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = role, onValueChange = { role = it }, singleLine = true,
                    label = { Text(L.settings.roleAgents.roleTitle) }, placeholder = { Text(L.settings.roleAgents.roleHint) },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = instructions, onValueChange = { instructions = it },
                    label = { Text(L.settings.roleAgents.instructions) },
                    supportingText = { Text(L.settings.roleAgents.instructionsHint) },
                    minLines = 4, maxLines = 12,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = division, onValueChange = { division = it }, singleLine = true,
                        label = { Text(L.settings.roleAgents.division) },
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = department, onValueChange = { department = it }, singleLine = true,
                        label = { Text(L.settings.roleAgents.department) },
                        modifier = Modifier.weight(1f)
                    )
                }
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = voiceName, onValueChange = { voiceName = it }, singleLine = true,
                    label = { Text(L.settings.roleAgents.voice) },
                    supportingText = { Text(L.settings.roleAgents.voiceHint) },
                    modifier = Modifier.fillMaxWidth()
                )
                Text(L.settings.roleAgents.reportsTo, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ReportsChip(L.settings.roleAgents.none, reportsToId == null) { reportsToId = null }
                    allAgents.filter { it.id != entry.id }.forEach { other ->
                        ReportsChip(other.displayName.ifBlank { L.common.untitled }, reportsToId == other.id) { reportsToId = other.id }
                    }
                }
                Spacer(Modifier.height(14.dp))
                Text(L.settings.roleAgents.runsOn, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                BackendOption(L.settings.roleAgents.anyAgent, preferred == null) { preferred = null }
                AgentKind.entries.forEach { kind ->
                    BackendOption(kindLabel(kind), preferred == kind) { preferred = kind }
                }
                Spacer(Modifier.height(14.dp))
                Text(L.settings.roleAgents.skills, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Text(L.settings.roleAgents.skillsHint, fontSize = 11.5.sp, lineHeight = 15.sp, color = muted)
                Spacer(Modifier.height(6.dp))
                when {
                    preferred == null -> Text(L.settings.roleAgents.skillsNeedAgent, fontSize = 12.5.sp, color = muted)
                    skillsLoading -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text(L.settings.roleAgents.skillsLoading, fontSize = 12.5.sp, color = muted)
                    }
                    skills.isNullOrEmpty() -> Text(L.settings.roleAgents.skillsEmpty, fontSize = 12.5.sp, color = muted)
                    else -> skills.orEmpty().forEach { s ->
                        val picked = s.id in pickedSkills
                        Row(
                            Modifier.fillMaxWidth().clip(androidx.compose.foundation.shape.RoundedCornerShape(10.dp)).clickable {
                                pickedSkills = if (picked) pickedSkills - s.id else pickedSkills + s.id
                            }.semantics { this.role = Role.Checkbox; toggleableState = ToggleableState(picked) }.padding(vertical = 4.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(checked = picked, onCheckedChange = {
                                pickedSkills = if (it) pickedSkills + s.id else pickedSkills - s.id
                            })
                            Column(Modifier.weight(1f)) {
                                Text(s.name.ifBlank { s.id }, fontSize = 13.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (s.description.isNotBlank()) {
                                    Text(s.description, fontSize = 11.5.sp, lineHeight = 15.sp, color = muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                Row(
                    Modifier.fillMaxWidth().clip(androidx.compose.foundation.shape.RoundedCornerShape(10.dp))
                        .toggleRowSemantics(enabled, { enabled = it }).padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(L.settings.roleAgents.onLabel, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    }
                    Spacer(Modifier.width(8.dp))
                    Switch(checked = enabled, onCheckedChange = { enabled = it }, modifier = Modifier.mergedIntoRow())
                }
                Spacer(Modifier.height(6.dp))
            }
        },
        confirmButton = {
            Button(
                enabled = name.isNotBlank() || instructions.isNotBlank(),
                onClick = {
                    onSave(
                        entry.copy(
                            name = name.trim(), role = role.trim(), instructions = instructions.trim(),
                            division = division.trim(), department = department.trim(),
                            voiceName = voiceName.trim(), reportsToId = reportsToId,
                            preferredAgent = preferred, skillIds = pickedSkills.toList(), enabled = enabled
                        )
                    )
                }
            ) { Text(L.common.save) }
        },
        dismissButton = {
            Row {
                if (!isNew) TextButton(onClick = { confirmDelete = true }) { Text(L.common.delete, color = MaterialTheme.colorScheme.error) }
                TextButton(onClick = onDismiss) { Text(L.common.cancel) }
            }
        }
    )

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(L.settings.roleAgents.deleteTitle) },
            text = { Text(L.settings.roleAgents.deleteBody) },
            confirmButton = { TextButton(onClick = { confirmDelete = false; onDelete() }) { Text(L.common.delete, color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(L.common.cancel) } }
        )
    }
}

@Composable
private fun BackendOption(title: String, selected: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(androidx.compose.foundation.shape.RoundedCornerShape(10.dp))
            .selectable(selected = selected, onClick = onSelect).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = onSelect)
        Text(title, fontSize = 14.sp)
    }
}
