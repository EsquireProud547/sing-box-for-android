package io.nekohasekai.sfa.compose.screen.override

import android.os.Process
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import io.nekohasekai.libbox.checkConfig
import io.nekohasekai.sfa.R
import io.nekohasekai.sfa.bg.RootPackageResolver
import io.nekohasekai.sfa.bg.ServiceTransitions
import io.nekohasekai.sfa.compat.CodeEditorSyntax
import io.nekohasekai.sfa.compat.ProfileCodeEditor
import io.nekohasekai.sfa.compat.ProfileEditorColors
import io.nekohasekai.sfa.compose.base.UiEvent
import io.nekohasekai.sfa.compose.base.rememberApplyServiceChangeNotifier
import io.nekohasekai.sfa.compose.topbar.LocalScaffoldPadding
import io.nekohasekai.sfa.compose.topbar.OverrideTopBar
import io.nekohasekai.sfa.constant.ServiceMode
import io.nekohasekai.sfa.constant.Status
import io.nekohasekai.sfa.database.OverrideItem
import io.nekohasekai.sfa.database.OverrideManager
import io.nekohasekai.sfa.database.Profile
import io.nekohasekai.sfa.database.ProfileManager
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.ktx.clipboardText
import io.nekohasekai.sfa.override.CompileResult
import io.nekohasekai.sfa.override.ConfigCompiler
import io.nekohasekai.sfa.override.OverrideEntry
import io.nekohasekai.sfa.override.RuntimeConfigHelper
import io.nekohasekai.sfa.utils.DiagnosticRedaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class EditOverrideEditorViewModel : ViewModel() {
    var codeText: String = ""
    var initialized: Boolean = false
    var savedOverrideId: Long? = null
    var savedSuccessfully: Boolean = false
    internal var pendingDraft: OverrideDraft? = null
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditOverrideScreen(
    navController: NavController,
    overrideId: Long,
    initialType: String = OverrideItem.TYPE_JS,
    serviceStatus: Status = Status.Stopped,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val notifyApplyChange = rememberApplyServiceChangeNotifier(serviceStatus)
    // Keep editor body in a ViewModel instead of rememberSaveable (Bundle) so editing up to
    // MAX_OVERRIDE_IMPORT_BYTES (2 MB) never triggers TransactionTooLargeException on rotation/backgrounding.
    val editorState: EditOverrideEditorViewModel = viewModel(key = "edit_override_$overrideId")

    var existingItem by remember { mutableStateOf<OverrideItem?>(null) }
    var name by rememberSaveable(overrideId) { mutableStateOf("") }
    var type by rememberSaveable(overrideId) { mutableStateOf(initialType) }
    var scopeProfileId by rememberSaveable(overrideId) { mutableLongStateOf(OverrideItem.SCOPE_GLOBAL) }
    var remoteUrl by rememberSaveable(overrideId) { mutableStateOf("") }
    var autoUpdate by rememberSaveable(overrideId) { mutableStateOf(false) }
    var updateViaProxy by rememberSaveable(overrideId) { mutableStateOf(false) }
    var draftFetchedAtMs by rememberSaveable(overrideId) { mutableLongStateOf(0L) }
    var initialized by remember(overrideId) { mutableStateOf(editorState.initialized) }
    var profiles by remember { mutableStateOf<List<Profile>>(emptyList()) }
    var scopeExpanded by remember { mutableStateOf(false) }
    var showSettingsPanel by rememberSaveable(overrideId) { mutableStateOf(overrideId <= 0) }
    var editorRef by remember { mutableStateOf<ProfileCodeEditor?>(null) }
    var canUndo by remember { mutableStateOf(false) }
    var canRedo by remember { mutableStateOf(false) }
    var debugResult by remember { mutableStateOf<CompileResult?>(null) }
    var isSaving by remember { mutableStateOf(false) }
    var isTesting by remember { mutableStateOf(false) }
    var isActiveComposition by remember { mutableStateOf(true) }

    LaunchedEffect(overrideId) {
        if (editorState.savedSuccessfully) {
            navController.navigateUp()
            return@LaunchedEffect
        }
        val effectiveOverrideId = editorState.savedOverrideId ?: overrideId
        if (!editorState.initialized && effectiveOverrideId <= 0 && editorState.pendingDraft == null) {
            editorState.pendingDraft = OverrideDraftStore.consume()
        }
        val draft = if (!editorState.initialized && effectiveOverrideId <= 0) editorState.pendingDraft else null
        val (loadedItem, loadedContent, loadedProfiles) = withContext(Dispatchers.IO) {
            val profs = ProfileManager.list()
            if (effectiveOverrideId > 0) {
                val item = OverrideManager.get(effectiveOverrideId)
                val content = if (!editorState.initialized) item?.let { OverrideManager.readContent(it) } ?: "" else editorState.codeText
                Triple(item, content, profs)
            } else {
                val content = if (!editorState.initialized) {
                    draft?.content ?: defaultTemplateFor(draft?.type ?: initialType)
                } else {
                    editorState.codeText
                }
                Triple(null, content, profs)
            }
        }
        profiles = loadedProfiles
        existingItem = loadedItem
        if (effectiveOverrideId > 0 && loadedItem == null) {
            Toast.makeText(context, R.string.error_title, Toast.LENGTH_SHORT).show()
            navController.navigateUp()
            return@LaunchedEffect
        }
        if (!editorState.initialized) {
            if (loadedItem != null) {
                name = loadedItem.name
                type = loadedItem.type
                scopeProfileId = loadedItem.scopeProfileId
                remoteUrl = loadedItem.remoteUrl
                autoUpdate = loadedItem.autoUpdate
                updateViaProxy = loadedItem.updateViaProxy
            } else if (draft != null) {
                name = draft.name
                type = draft.type
                remoteUrl = draft.remoteUrl
                updateViaProxy = draft.updateViaProxy
                draftFetchedAtMs = draft.fetchedAtMs
            }
            editorState.codeText = loadedContent
            editorState.pendingDraft = null
            editorState.initialized = true
            initialized = true
            editorRef?.setSyntax(syntaxForType(type))
            editorRef?.setText(editorState.codeText)
        }
        canUndo = editorRef?.canUndo() ?: false
        canRedo = editorRef?.canRedo() ?: false
    }

    DisposableEffect(Unit) {
        onDispose {
            isActiveComposition = false
            // Snapshot editor body on teardown (e.g. config change) instead of copying up to
            // 2 MB of text on every keystroke.
            editorRef?.let { editorState.codeText = it.getText() }
            editorRef?.release()
            editorRef = null
        }
    }

    fun currentCodeText(): String = editorRef?.getText() ?: editorState.codeText

    val scopeLabel = if (scopeProfileId == OverrideItem.SCOPE_GLOBAL) {
        stringResource(R.string.override_scope_global)
    } else {
        profiles.find { it.id == scopeProfileId }?.name ?: "#$scopeProfileId"
    }

    fun saveOverride() {
        if (isSaving || !initialized || (overrideId > 0 && existingItem == null)) return
        val targetRemoteUrl = remoteUrl.trim()
        if (
            targetRemoteUrl.isNotEmpty() &&
            !targetRemoteUrl.startsWith("http://", ignoreCase = true) &&
            !targetRemoteUrl.startsWith("https://", ignoreCase = true)
        ) {
            Toast.makeText(context, R.string.override_invalid_url, Toast.LENGTH_SHORT).show()
            return
        }
        isSaving = true
        val code = currentCodeText()
        val existingId = existingItem?.id ?: editorState.savedOverrideId
        val resolvedName = name.ifBlank { "Override (${type.uppercase()})" }
        val targetType = type
        val targetScopeId = scopeProfileId
        val targetAutoUpdate = targetRemoteUrl.isNotEmpty() && autoUpdate
        val targetUpdateViaProxy = targetRemoteUrl.isNotEmpty() && updateViaProxy
        val appContext = context.applicationContext
        ServiceTransitions.scope.launch {
            var createdId: Long? = null
            val saveError = try {
                if (existingId == null) {
                    val newItem = OverrideItem(
                        name = resolvedName,
                        type = targetType,
                        scopeProfileId = targetScopeId,
                        remoteUrl = targetRemoteUrl,
                        autoUpdate = targetAutoUpdate,
                        updateViaProxy = targetUpdateViaProxy,
                        lastUpdated = if (targetRemoteUrl.isNotEmpty()) draftFetchedAtMs else 0L,
                    )
                    createdId = OverrideManager.create(newItem, code).id
                } else {
                    // Reload the latest DB row to avoid clobbering concurrent enabled/userOrder/scriptOptionsJson updates.
                    val latest = OverrideManager.get(existingId)
                        ?: error("Override no longer exists")
                    val updated = latest.copy(
                        name = resolvedName,
                        type = targetType,
                        scopeProfileId = targetScopeId,
                        remoteUrl = targetRemoteUrl,
                        autoUpdate = targetAutoUpdate,
                        updateViaProxy = targetUpdateViaProxy,
                    )
                    val rows = OverrideManager.update(updated, code)
                    check(rows > 0) { "Override no longer exists" }
                }
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                e
            }
            withContext(Dispatchers.Main) {
                isSaving = false
                if (saveError == null) {
                    if (createdId != null) {
                        editorState.savedOverrideId = createdId
                    }
                    editorState.savedSuccessfully = true
                    Toast.makeText(appContext, R.string.override_saved, Toast.LENGTH_SHORT).show()
                    notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload)
                    if (isActiveComposition) {
                        navController.navigateUp()
                    }
                } else {
                    Toast.makeText(
                        appContext,
                        DiagnosticRedaction.formatThrowable(saveError),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }

    fun runDebugTest() {
        if (isTesting || !initialized) return
        isTesting = true
        val code = currentCodeText()
        val testName = name.ifBlank { "Test" }
        val testType = type
        val testScriptOptions = existingItem?.scriptOptionsJson ?: "{}"
        scope.launch(Dispatchers.IO) {
            val result = try {
                val selectedId = Settings.selectedProfile
                val profile = if (selectedId != -1L) ProfileManager.get(selectedId) else null
                val baseConfig = profile?.let {
                    runCatching { File(it.typed.path).readText() }.getOrNull()
                }?.takeIf { it.isNotBlank() } ?: DEFAULT_TEST_CONFIG

                val tempItem = OverrideItem(
                    name = testName,
                    type = testType,
                    enabled = true,
                    scriptOptionsJson = testScriptOptions,
                )
                val resolvedUids = if (Settings.runMode == ServiceMode.ROOT_TUN && Settings.perAppProxyEnabled) {
                    try {
                        RootPackageResolver.resolveUids(Settings.getEffectivePerAppProxyList())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        emptyList()
                    }
                } else {
                    emptyList()
                }
                ConfigCompiler.compile(
                    rawConfig = baseConfig,
                    overrides = listOf(OverrideEntry(tempItem, code)),
                    tunParams = RuntimeConfigHelper.buildRuntimeTunParams(
                        runMode = Settings.runMode,
                        packageName = context.packageName,
                        myUid = Process.myUid(),
                        resolvedUids = resolvedUids,
                        includeVpnPerAppAndAutoRedirect = true,
                        ensureTunInbound = Settings.runMode == ServiceMode.VPN,
                        ensureLocalProxyInbound = Settings.runMode == ServiceMode.ROOT_TUN &&
                            RuntimeConfigHelper.shouldEnsureRootLocalProxy(),
                    ),
                    disableAllOverrides = false,
                    validator = { checkConfig(it) },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (err: Throwable) {
                CompileResult(
                    compiledJson = "",
                    error = DiagnosticRedaction.formatThrowable(err),
                )
            }
            withContext(Dispatchers.Main) {
                isTesting = false
                debugResult = result
            }
        }
    }

    OverrideTopBar {
        TopAppBar(
            title = {
                Column {
                    Text(
                        text = if (overrideId > 0) stringResource(R.string.override_edit) else stringResource(R.string.override_add),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!showSettingsPanel) {
                        val subtitle = if (name.isNotBlank()) {
                            "$name · ${type.uppercase()} · $scopeLabel"
                        } else {
                            "${type.uppercase()} · $scopeLabel"
                        }
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            },
            navigationIcon = {
                IconButton(onClick = { navController.navigateUp() }) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.content_description_back),
                    )
                }
            },
            actions = {
                IconButton(onClick = { showSettingsPanel = !showSettingsPanel }) {
                    Icon(
                        imageVector = if (showSettingsPanel) Icons.Default.ExpandLess else Icons.Default.Tune,
                        contentDescription = stringResource(R.string.override_settings),
                        tint = if (showSettingsPanel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    )
                }
                IconButton(enabled = initialized && !isTesting, onClick = { runDebugTest() }) {
                    Icon(
                        imageVector = Icons.Default.PlayArrow,
                        contentDescription = stringResource(R.string.override_test_debug),
                    )
                }
                IconButton(
                    enabled = initialized && !isSaving && (overrideId <= 0 || existingItem != null),
                    onClick = { saveOverride() },
                ) {
                    Icon(
                        imageVector = Icons.Default.Save,
                        contentDescription = stringResource(R.string.save),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.surface,
            ),
        )
    }

    val scaffoldPadding = LocalScaffoldPadding.current
    val colorScheme = MaterialTheme.colorScheme
    val editorColors = remember(colorScheme) {
        ProfileEditorColors(
            background = colorScheme.background.toArgb(),
            foreground = colorScheme.onSurface.toArgb(),
            lineNumber = colorScheme.onSurfaceVariant.toArgb(),
            lineNumberBackground = colorScheme.background.toArgb(),
            selectionBackground = colorScheme.primary.copy(alpha = 0.35f).toArgb(),
            currentLineBackground = colorScheme.surfaceContainer.toArgb(),
            cursor = colorScheme.primary.toArgb(),
            matchedTextBackground = colorScheme.tertiary.copy(alpha = 0.35f).toArgb(),
            comment = colorScheme.onSurfaceVariant.toArgb(),
            key = colorScheme.primary.toArgb(),
            string = colorScheme.tertiary.toArgb(),
            number = colorScheme.secondary.toArgb(),
            literal = colorScheme.primary.toArgb(),
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .imePadding()
            .padding(
                top = scaffoldPadding.calculateTopPadding(),
                bottom = scaffoldPadding.calculateBottomPadding(),
            ),
    ) {
        AnimatedVisibility(
            visible = showSettingsPanel,
            enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
            exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut(),
        ) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text(stringResource(R.string.override_name)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    OutlinedTextField(
                        value = remoteUrl,
                        onValueChange = { remoteUrl = it },
                        label = { Text(stringResource(R.string.override_remote_url)) },
                        placeholder = { Text(stringResource(R.string.override_url_hint)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    if (remoteUrl.isNotBlank()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                Text(
                                    text = stringResource(R.string.override_auto_update),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Text(
                                    text = stringResource(R.string.override_auto_update_desc),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = autoUpdate,
                                onCheckedChange = { autoUpdate = it },
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                Text(
                                    text = stringResource(R.string.update_via_proxy),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                            Switch(
                                checked = updateViaProxy,
                                onCheckedChange = { updateViaProxy = it },
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.override_type),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(end = 4.dp),
                        )
                        listOf(OverrideItem.TYPE_JS, OverrideItem.TYPE_YAML, OverrideItem.TYPE_JSON).forEach { targetType ->
                            FilterChip(
                                selected = type == targetType,
                                onClick = {
                                    if (type != targetType) {
                                        val prev = currentCodeText()
                                        type = targetType
                                        editorRef?.setSyntax(syntaxForType(targetType))
                                        if (overrideId <= 0 && prev.trim() in ALL_DEFAULT_TEMPLATES) {
                                            val nextTemplate = defaultTemplateFor(targetType)
                                            editorState.codeText = nextTemplate
                                            editorRef?.setText(nextTemplate)
                                        }
                                    }
                                },
                                label = { Text(targetType.uppercase()) },
                            )
                        }
                        Spacer(modifier = Modifier.weight(1f))
                        TextButton(
                            onClick = {
                                val sample = sampleTemplateFor(type)
                                editorState.codeText = sample
                                editorRef?.setText(sample)
                                canUndo = editorRef?.canUndo() ?: false
                                canRedo = editorRef?.canRedo() ?: false
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        ) {
                            Text(stringResource(R.string.override_load_sample))
                        }
                    }

                    Box(modifier = Modifier.fillMaxWidth()) {
                        OutlinedTextField(
                            value = scopeLabel,
                            onValueChange = {},
                            readOnly = true,
                            label = { Text(stringResource(R.string.override_scope)) },
                            trailingIcon = {
                                Icon(Icons.Default.ArrowDropDown, contentDescription = null)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Box(
                            modifier = Modifier
                                .matchParentSize()
                                .clickable { scopeExpanded = true },
                        )
                        DropdownMenu(
                            expanded = scopeExpanded,
                            onDismissRequest = { scopeExpanded = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.override_scope_global)) },
                                onClick = {
                                    scopeProfileId = OverrideItem.SCOPE_GLOBAL
                                    scopeExpanded = false
                                },
                            )
                            profiles.forEach { profile ->
                                DropdownMenuItem(
                                    text = { Text(profile.name) },
                                    onClick = {
                                        scopeProfileId = profile.id
                                        scopeExpanded = false
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = 12.dp, vertical = 4.dp)
                .clipToBounds(),
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.background,
            tonalElevation = 1.dp,
        ) {
            AndroidView(
                factory = { ctx ->
                    ProfileCodeEditor(ctx, syntaxForType(type)).also { editor ->
                        editor.onTextChanged = {
                            canUndo = editor.canUndo()
                            canRedo = editor.canRedo()
                        }
                        editor.applyColors(editorColors)
                        editor.setText(editorState.codeText)
                        editorRef = editor
                    }.view
                },
                update = {
                    editorRef?.applyColors(editorColors)
                },
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background),
            )
        }

        // Bottom editor bar matching EditProfileContentScreen
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            shape = RoundedCornerShape(12.dp),
            tonalElevation = 3.dp,
            color = MaterialTheme.colorScheme.surfaceContainer,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = {
                        editorRef?.let {
                            it.undo()
                            canUndo = it.canUndo()
                            canRedo = it.canRedo()
                        }
                    },
                    enabled = canUndo,
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Undo,
                        contentDescription = stringResource(R.string.menu_undo),
                        modifier = Modifier.size(18.dp),
                        tint = if (canUndo) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
                    )
                }
                IconButton(
                    onClick = {
                        editorRef?.let {
                            it.redo()
                            canUndo = it.canUndo()
                            canRedo = it.canRedo()
                        }
                    },
                    enabled = canRedo,
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Redo,
                        contentDescription = stringResource(R.string.menu_redo),
                        modifier = Modifier.size(18.dp),
                        tint = if (canRedo) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
                    )
                }
                IconButton(
                    onClick = {
                        val pasted = clipboardText
                        if (pasted.isNullOrEmpty()) {
                            Toast.makeText(context, R.string.override_clipboard_empty, Toast.LENGTH_SHORT).show()
                        } else if (overrideId <= 0 && currentCodeText().trim() in ALL_DEFAULT_TEMPLATES) {
                            val detected = detectOverrideType(null, pasted)
                            type = detected
                            editorRef?.setSyntax(syntaxForType(detected))
                            editorState.codeText = pasted
                            editorRef?.setText(pasted)
                            canUndo = editorRef?.canUndo() ?: false
                            canRedo = editorRef?.canRedo() ?: false
                        } else {
                            editorRef?.insertSymbol(pasted)
                            canUndo = editorRef?.canUndo() ?: false
                            canRedo = editorRef?.canRedo() ?: false
                        }
                    },
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.ContentPaste,
                        contentDescription = stringResource(R.string.override_paste_code),
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
                VerticalDivider(
                    modifier = Modifier
                        .height(22.dp)
                        .padding(horizontal = 6.dp),
                )
                val quickSymbols = when (type) {
                    OverrideItem.TYPE_YAML -> listOf(":", "-", "+", "!", "  ", "\"", "[", "]", "#")
                    OverrideItem.TYPE_JSON -> listOf("{", "}", "[", "]", "\"", ":", ",", "  ")
                    else -> listOf("{", "}", "(", ")", "[", "]", "\"", ":", ",", "=>", ";", "  ")
                }
                quickSymbols.forEach { symbol ->
                    TextButton(
                        onClick = { editorRef?.insertSymbol(symbol) },
                        modifier = Modifier.height(34.dp),
                        shape = RoundedCornerShape(6.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                    ) {
                        Text(
                            text = if (symbol == "  ") "⇥" else symbol,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
    }

    debugResult?.let { result ->
        ModalBottomSheet(
            onDismissRequest = { debugResult = null },
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.override_debug_result),
                        style = MaterialTheme.typography.titleLarge,
                    )
                    IconButton(
                        onClick = {
                            val copied = runCatching {
                                // Guard Android's ~1 MB Binder transaction limit on clipboard IPC.
                                clipboardText = if (result.compiledJson.length > 262_144) {
                                    result.compiledJson.take(262_144)
                                } else {
                                    result.compiledJson
                                }
                            }.isSuccess
                            if (copied) {
                                Toast.makeText(context, R.string.toast_copied_to_clipboard, Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(context, R.string.error_title, Toast.LENGTH_SHORT).show()
                            }
                        },
                    ) {
                        Icon(Icons.Default.ContentCopy, contentDescription = null)
                    }
                }

                val isPass = result.error == null
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = if (isPass) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.errorContainer,
                    ),
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            imageVector = if (isPass) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline,
                            contentDescription = null,
                            tint = if (isPass) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onErrorContainer,
                        )
                        Text(
                            text = if (isPass) {
                                stringResource(R.string.override_validation_pass)
                            } else {
                                stringResource(R.string.override_validation_error, result.error ?: "")
                            },
                            color = if (isPass) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }

                if (result.logs.isNotEmpty()) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.override_console_logs),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            result.logs.forEach { entry ->
                                Text(
                                    text = "[${entry.level}] ${entry.message}",
                                    fontFamily = FontFamily.Monospace,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                    }
                }

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                ) {
                    val compiledChunks = remember(result.compiledJson) {
                        result.compiledJson.lineSequence().chunked(40).map { it.joinToString("\n") }.toList()
                    }
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.override_compiled_json),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        SelectionContainer {
                            LazyColumn(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 360.dp),
                            ) {
                                items(compiledChunks.size) { index ->
                                    Text(
                                        text = compiledChunks[index],
                                        fontFamily = FontFamily.Monospace,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }
}

private fun syntaxForType(type: String): CodeEditorSyntax = when (type) {
    OverrideItem.TYPE_JSON -> CodeEditorSyntax.JSON
    else -> CodeEditorSyntax.PLAIN
}

private fun defaultTemplateFor(type: String): String = when (type) {
    OverrideItem.TYPE_YAML -> DEFAULT_YAML_TEMPLATE
    OverrideItem.TYPE_JSON -> DEFAULT_JSON_TEMPLATE
    else -> DEFAULT_JS_TEMPLATE
}

private fun sampleTemplateFor(type: String): String = when (type) {
    OverrideItem.TYPE_YAML -> SAMPLE_YAML_TEMPLATE
    OverrideItem.TYPE_JSON -> DEFAULT_JSON_TEMPLATE
    else -> SAMPLE_JS_TEMPLATE
}

private const val DEFAULT_JS_TEMPLATE = "function main(config, ctx) {\n  return config;\n}\n"
private const val DEFAULT_YAML_TEMPLATE = "# YAML override\nlog:\n  level: info\n"
private const val DEFAULT_JSON_TEMPLATE = "{\n  \"log\": {\n    \"level\": \"info\"\n  }\n}\n"

private val SAMPLE_JS_TEMPLATE = """
// Declare UI-linked boolean switches:
const NARABOX_OPTIONS = {
  forceInfoLog: false,
  bypassLan: true,
};

function main(config, ctx) {
  console.log("Running JS override in mode:", ctx.runMode);
  if (NARABOX_OPTIONS.forceInfoLog) {
    config.log = Object.assign({}, config.log || {}, { level: "info" });
  }
  if (NARABOX_OPTIONS.bypassLan && config.route && Array.isArray(config.route.rules)) {
    config.route.rules.unshift({ ip_is_private: true, outbound: "direct" });
  }
  return config;
}
""".trimIndent()

private val SAMPLE_YAML_TEMPLATE = """
# Declarative YAML patch (+key prepend, key+ append, key! replace, -key delete)
log:
  level: info
route:
  +rules:
    - ip_is_private: true
      outbound: direct
""".trimIndent()

private val ALL_DEFAULT_TEMPLATES = setOf(
    DEFAULT_JS_TEMPLATE.trim(),
    DEFAULT_YAML_TEMPLATE.trim(),
    DEFAULT_JSON_TEMPLATE.trim(),
)

private val DEFAULT_TEST_CONFIG = """
{
  "log": { "level": "info" },
  "inbounds": [
    { "type": "tun", "tag": "tun-in", "address": ["172.19.0.1/30"], "auto_route": true }
  ],
  "outbounds": [
    { "type": "direct", "tag": "direct" }
  ],
  "route": {
    "rules": []
  }
}
""".trimIndent()
