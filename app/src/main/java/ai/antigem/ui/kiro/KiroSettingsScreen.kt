package ai.antigem.ui.kiro

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.agent.kiro.KiroChatBackend
import ai.antigem.data.agent.kiro.KiroState
import ai.antigem.i18n.L
import ai.antigem.ui.claude.ClaudeCard
import ai.antigem.ui.components.KiroAccent
import ai.antigem.domain.model.AgentKind
import kotlinx.coroutines.launch

/** The pages of Settings → Kiro (each opens from the Kiro row list). */
enum class KiroSettingsPage(private val titleText: () -> String, private val subtitleText: () -> String) {
    ACCOUNT({ L.common.accountCli }, { L.kiro.settings.signInAndInstallKiro }),
    MODELS({ L.common.models }, { L.kiro.settings.theModelKiroUsesForNewChats }),
    SKILLS({ L.common.skills }, { L.kiro.settings.addSkillsFromGithub })
;
    val title: String get() = titleText()
    val subtitle: String get() = subtitleText()
}

/** Settings → Kiro: one row per page, each with its current state. */
@Composable
fun KiroSettingsGroup(backend: KiroChatBackend, cardBg: Color, onOpen: (KiroSettingsPage) -> Unit) {
    val state by backend.state.collectAsState()
    val selected by backend.selectedModelId.collectAsState()
    val models by backend.availableModels.collectAsState()
    LaunchedEffect(Unit) { backend.refreshStatus() }
    fun row(page: KiroSettingsPage, icon: androidx.compose.ui.graphics.vector.ImageVector, value: String? = null, valueColor: Color? = null) =
        ai.antigem.ui.settings.SettingsRowItem(icon, KiroAccent, page.title, value, valueColor) { onOpen(page) }
    val ready = state == KiroState.READY
    val modelName = models.find { it.id == selected }?.displayName ?: selected.takeIf { it.isNotBlank() }
    ai.antigem.ui.settings.SettingsRowList(
        cardBg = cardBg,
        groups = listOf(
            listOf(
                row(KiroSettingsPage.ACCOUNT, Icons.Outlined.AccountCircle, state.label,
                    if (ready) KiroAccent else MaterialTheme.colorScheme.error),
                row(KiroSettingsPage.MODELS, Icons.Outlined.Tune, modelName ?: L.common.default),
                row(KiroSettingsPage.SKILLS, Icons.Outlined.Psychology)
            )
        )
    )
}

/** One page of Settings → Kiro. */
@Composable
fun KiroSettingsScreen(backend: KiroChatBackend, page: KiroSettingsPage = KiroSettingsPage.ACCOUNT) {
    if (page == KiroSettingsPage.SKILLS) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            ai.antigem.ui.settings.AgentSkillsPanel(AgentKind.KIRO, KiroAccent)
        }
        return
    }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val state by backend.state.collectAsState()
    val status by backend.status.collectAsState()
    val job by backend.cliJob.collectAsState()
    val selected by backend.selectedModelId.collectAsState()
    val models by backend.availableModels.collectAsState()
    val modelsError by backend.modelsError.collectAsState()
    val refreshingModels by backend.isRefreshingModels.collectAsState()
    val jobRunning = job?.running == true
    var loading by remember { mutableStateOf(false) }
    var restarting by remember { mutableStateOf(false) }
    val container by backend.prefs.container.collectAsState()
    val bin by backend.prefs.bin.collectAsState()
    var containerField by remember(container) { mutableStateOf(container) }
    var binField by remember(bin) { mutableStateOf(bin) }
    var apiKey by remember { mutableStateOf("") }
    var keySaved by remember { mutableStateOf(false) }

    suspend fun reload() {
        loading = true
        backend.refreshStatus()
        loading = false
    }
    LaunchedEffect(Unit) {
        backend.refreshCliJob()
        reload()
    }
    LaunchedEffect(page) { if (page == KiroSettingsPage.MODELS) backend.refreshModels() }
    LaunchedEffect(jobRunning) { if (!jobRunning && job != null) backend.refreshStatus() }

    fun open(url: String) = runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // ---- CLI (install, update, restart)
        if (page == KiroSettingsPage.ACCOUNT) ClaudeCard {
            Text(L.kiro.settings.kiroCli, fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Text(
                listOfNotNull(
                    status?.version?.let { L.kiro.settings.kiroValue(it) },
                    status?.container?.takeIf { it.isNotBlank() }?.let { L.kiro.settings.runsInTheContainer(it) },
                    if (status?.running == true) L.common.running else if (status?.installed == true) L.kiro.settings.startsWhenNeeded else null
                ).joinToString(" · ").ifBlank { state.label },
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
            )
            status?.binary?.let {
                Spacer(Modifier.height(4.dp))
                Text(it, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f))
            }
            if (state == KiroState.NOT_INSTALLED) {
                Spacer(Modifier.height(8.dp))
                Text(L.kiro.settings.kiroIsNotInstalledHere, fontSize = 12.5.sp, lineHeight = 17.sp)
                if (status?.termux_native == true) Text(
                    L.kiro.settings.termuxWarning,
                    fontSize = 11.5.sp, lineHeight = 16.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (state == KiroState.NOT_INSTALLED) {
                    Button(
                        onClick = { backend.startCliJob("install") },
                        enabled = !jobRunning,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = KiroAccent, contentColor = Color.White)
                    ) { Text(if (jobRunning) L.common.installing else L.kiro.settings.installKiro) }
                } else {
                    OutlinedButton(onClick = { backend.startCliJob("update") }, enabled = !jobRunning, shape = RoundedCornerShape(12.dp)) {
                        Text(if (jobRunning) L.common.checking else L.common.checkForUpdates)
                    }
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(
                        onClick = {
                            restarting = true
                            backend.restartServer { err ->
                                restarting = false
                                ai.antigem.ui.components.AppToastHelper.showToast(
                                    err ?: L.kiro.settings.kiroRestarted,
                                    if (err == null) ai.antigem.ui.components.ChatToastType.SUCCESS else ai.antigem.ui.components.ChatToastType.ERROR
                                )
                            }
                        },
                        enabled = !restarting && !jobRunning,
                        shape = RoundedCornerShape(12.dp)
                    ) { Text(if (restarting) L.common.restarting else L.common.restart) }
                }
                if (jobRunning || restarting) {
                    Spacer(Modifier.width(10.dp))
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = KiroAccent)
                }
            }
            job?.let { j ->
                Spacer(Modifier.height(8.dp))
                Text(
                    L.kiro.settings.jobLine(
                        if (j.kind == "login") L.common.signIn else if (j.kind == "update") L.common.update else L.common.install,
                        when {
                            j.running -> L.kiro.settings.jobRunning
                            j.exit_code == 0 -> L.kiro.settings.jobDone
                            else -> L.kiro.settings.jobFailed
                        }
                    ),
                    fontSize = 12.sp,
                    color = if (!j.running && j.exit_code != 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                )
                if (j.log.isNotBlank()) Text(
                    j.log.trim().lines().takeLast(14).joinToString("\n"),
                    fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, lineHeight = 14.sp,
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp).clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f)).padding(8.dp)
                )
                if (j.kind == "login" && (j.login_url.isNotBlank() || j.login_code.isNotBlank())) {
                    Spacer(Modifier.height(8.dp))
                    if (j.login_url.isNotBlank()) Button(
                        onClick = { open(j.login_url) },
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = KiroAccent, contentColor = Color.White)
                    ) { Text(L.kiro.settings.openSignInPage) }
                    if (j.login_code.isNotBlank()) Text(
                        L.kiro.settings.signInCodeIs(j.login_code),
                        fontSize = 13.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                    Text(
                        L.kiro.settings.deviceFlowHint,
                        fontSize = 11.sp, lineHeight = 15.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
            }
            Text(
                L.kiro.settings.restartEndsRunningReplies,
                fontSize = 11.sp, lineHeight = 15.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f), modifier = Modifier.padding(top = 8.dp)
            )
            status?.error?.takeIf { state != KiroState.READY }?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.error, maxLines = 5, overflow = TextOverflow.Ellipsis)
            }
            status?.logs?.takeLast(6)?.takeIf { it.isNotEmpty() }?.let { lines ->
                Spacer(Modifier.height(6.dp))
                Text(
                    lines.joinToString("\n"), fontSize = 10.sp, fontFamily = FontFamily.Monospace, lineHeight = 13.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f), maxLines = 10, overflow = TextOverflow.Ellipsis
                )
            }
        }

        // ---- account: the saved kiro-cli login, or an API key
        if (page == KiroSettingsPage.ACCOUNT) ClaudeCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ai.antigem.ui.agents.AgentMark(AgentKind.KIRO, size = 40.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(L.common.kiro, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    Text(
                        when {
                            status?.api_key_set == true -> L.kiro.settings.apiKeySaved
                            state == KiroState.READY -> L.agents.agentStatusUi.kiroCliLogin
                            else -> state.label
                        },
                        fontSize = 12.sp,
                        color = if (state == KiroState.READY) KiroAccent else MaterialTheme.colorScheme.error
                    )
                }
                if (loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else IconButton(onClick = { scope.launch { reload() } }) { Icon(Icons.Outlined.Refresh, L.common.refresh) }
            }
            Spacer(Modifier.height(10.dp))
            OutlinedButton(
                onClick = { backend.startLogin() },
                enabled = !jobRunning && state != KiroState.NOT_INSTALLED,
                shape = RoundedCornerShape(12.dp)
            ) { Text(L.kiro.settings.signInWithKiroCli) }
            Text(
                L.kiro.settings.signInHint,
                fontSize = 11.sp, lineHeight = 15.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                modifier = Modifier.padding(top = 6.dp)
            )

            Spacer(Modifier.height(14.dp))
            Text(L.kiro.settings.apiKey, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            OutlinedTextField(
                value = apiKey,
                onValueChange = { apiKey = it; keySaved = false },
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                singleLine = true,
                placeholder = { Text(L.kiro.settings.apiKeyPlaceholder) },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions.Default
            )
            Text(
                L.kiro.settings.apiKeyHint,
                fontSize = 11.sp, lineHeight = 15.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                modifier = Modifier.padding(top = 6.dp)
            )
            Spacer(Modifier.height(8.dp))
            Text(L.kiro.settings.whereKiroRuns, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            OutlinedTextField(
                value = containerField,
                onValueChange = { containerField = it },
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                singleLine = true,
                placeholder = { Text(L.kiro.settings.containerPlaceholder) },
                keyboardOptions = KeyboardOptions.Default
            )
            OutlinedTextField(
                value = binField,
                onValueChange = { binField = it },
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                singleLine = true,
                placeholder = { Text(L.kiro.settings.binaryPlaceholder) },
                keyboardOptions = KeyboardOptions.Default
            )
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = {
                        backend.saveApiKey(apiKey, containerField, binField) { err ->
                            if (err == null) {
                                keySaved = true
                                apiKey = ""
                            } else ai.antigem.ui.components.AppToastHelper.showToast(err, ai.antigem.ui.components.ChatToastType.ERROR)
                        }
                    },
                    enabled = apiKey.isNotBlank() && !jobRunning,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = KiroAccent, contentColor = Color.White)
                ) { Text(L.kiro.settings.saveAndRestart) }
                Spacer(Modifier.width(8.dp))
                if (status?.api_key_set == true) TextButton(
                    onClick = { backend.clearApiKey { err ->
                        if (err != null) ai.antigem.ui.components.AppToastHelper.showToast(err, ai.antigem.ui.components.ChatToastType.ERROR)
                    } }
                ) { Text(L.kiro.settings.clearKey) }
            }
            if (keySaved) Text(
                L.kiro.settings.apiKeySaved, fontSize = 11.5.sp, color = KiroAccent, modifier = Modifier.padding(top = 6.dp)
            )
        }

        // ---- models: the model new Kiro chats start with
        if (page == KiroSettingsPage.MODELS) ClaudeCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(L.kiro.settings.defaultModel, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Text(L.kiro.settings.theModelKiroUsesForNewChats, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                }
                IconButton(onClick = { backend.refreshModels() }) { Icon(Icons.Outlined.Refresh, L.common.refresh) }
            }
            Spacer(Modifier.height(8.dp))
            modelsError?.let {
                Text(
                    it, fontSize = 12.sp, lineHeight = 16.sp, color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(bottom = 6.dp)
                )
            }
            if (models.isEmpty() && refreshingModels) Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(16.dp), color = KiroAccent, strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Text(
                    L.kiro.settings.loadingModels, fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                )
            } else if (models.isEmpty()) Text(
                L.kiro.settings.modelsAppearWhenAChatStarts,
                fontSize = 12.sp, lineHeight = 16.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
            ) else models.forEach { m ->
                ai.antigem.ui.claude.PickerOption(
                    title = m.displayName,
                    description = m.description,
                    color = KiroAccent,
                    selected = m.id == selected,
                    icon = Icons.Outlined.Tune,
                    onClick = { backend.selectModel(m.id) }
                )
                Spacer(Modifier.height(6.dp))
            }
            if (selected.isNotBlank() && models.isEmpty()) Text(
                L.kiro.settings.currentValue(selected),
                fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 4.dp)
            )
        }
    }
}
