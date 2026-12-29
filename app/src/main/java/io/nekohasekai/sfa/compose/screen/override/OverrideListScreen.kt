package io.nekohasekai.sfa.compose.screen.override

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.DataObject
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import io.nekohasekai.sfa.R
import io.nekohasekai.sfa.bg.ServiceTransitions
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
import io.nekohasekai.sfa.utils.DiagnosticRedaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OverrideListScreen(
    navController: NavController,
    serviceStatus: Status = Status.Stopped,
) {
    OverrideTopBar {
        TopAppBar(
            title = { Text(stringResource(R.string.config_overrides)) },
            navigationIcon = {
                IconButton(onClick = { navController.navigateUp() }) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.content_description_back),
                    )
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.surface,
            ),
        )
    }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val notifyApplyChange = rememberApplyServiceChangeNotifier(serviceStatus)

    var overrides by remember { mutableStateOf<List<OverrideItem>>(emptyList()) }
    var profilesMap by remember { mutableStateOf<Map<Long, Profile>>(emptyMap()) }
    var disableAll by remember { mutableStateOf(Settings.disableAllOverrides) }
    var showImportSheet by remember { mutableStateOf(false) }
    var showUrlImportDialog by remember { mutableStateOf(false) }
    var optionsSheetItem by remember { mutableStateOf<OverrideItem?>(null) }
    var refreshingIds by remember { mutableStateOf<Set<Long>>(emptySet()) }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch(Dispatchers.IO) {
            try {
                val input = context.contentResolver.openInputStream(uri)
                    ?: error("Unable to open selected file")
                val bytes = input.use { stream ->
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val read = stream.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > MAX_OVERRIDE_IMPORT_BYTES) {
                            throw IllegalArgumentException(
                                context.getString(R.string.override_import_too_large),
                            )
                        }
                        output.write(buffer, 0, read)
                    }
                    output.toByteArray()
                }
                val content = String(bytes, StandardCharsets.UTF_8)
                if (content.isBlank()) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, R.string.override_import_empty, Toast.LENGTH_SHORT).show()
                    }
                    return@launch
                }
                val displayName = queryDisplayName(context, uri)
                val name = extractOverrideNameFromFileName(displayName)
                val detectedType = detectOverrideType(displayName, content)
                OverrideDraftStore.put(
                    OverrideDraft(
                        name = name,
                        type = detectedType,
                        content = content,
                    ),
                )
                withContext(Dispatchers.Main) {
                    navController.navigate("settings/overrides/edit/-1?type=$detectedType")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (err: Throwable) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        context,
                        DiagnosticRedaction.formatThrowable(err),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }

    val reloadJobRef = remember { AtomicReference<Job?>(null) }

    fun reloadList() {
        val nextJob = scope.launch(Dispatchers.IO) {
            val list = OverrideManager.list()
            val profs = ProfileManager.list().associateBy { it.id }
            withContext(Dispatchers.Main) {
                overrides = list
                profilesMap = profs
            }
        }
        reloadJobRef.getAndSet(nextJob)?.cancel()
    }

    LaunchedEffect(Unit) { reloadList() }

    DisposableEffect(Unit) {
        val cb = { reloadList() }
        OverrideManager.registerCallback(cb)
        onDispose { OverrideManager.unregisterCallback(cb) }
    }

    val scaffoldPadding = LocalScaffoldPadding.current

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        floatingActionButton = {
            FloatingActionButton(
                onClick = { showImportSheet = true },
                modifier = Modifier.padding(bottom = scaffoldPadding.calculateBottomPadding()),
            ) {
                Icon(Icons.Default.Add, contentDescription = stringResource(R.string.override_add))
            }
        },
    ) { _ ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surface)
                .padding(
                    top = scaffoldPadding.calculateTopPadding() + 8.dp,
                    bottom = scaffoldPadding.calculateBottomPadding() + 8.dp,
                ),
        ) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            ) {
                val toggleDisableAll = { checked: Boolean ->
                    disableAll = checked
                    ServiceTransitions.scope.launch {
                        Settings.disableAllOverrides = checked
                        withContext(Dispatchers.Main) {
                            notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload)
                        }
                    }
                }
                ListItem(
                    headlineContent = {
                        Text(
                            stringResource(R.string.disable_all_overrides),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    },
                    supportingContent = {
                        Text(
                            stringResource(R.string.disable_all_overrides_desc),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    leadingContent = {
                        Icon(
                            imageVector = Icons.Outlined.Block,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    },
                    trailingContent = {
                        Switch(
                            checked = disableAll,
                            onCheckedChange = { checked -> toggleDisableAll(checked) },
                        )
                    },
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { toggleDisableAll(!disableAll) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            if (overrides.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.override_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        bottom = 88.dp,
                    ),
                ) {
                    itemsIndexed(overrides, key = { _, item -> item.id }) { index, item ->
                        val scopeLabel = if (item.scopeProfileId == OverrideItem.SCOPE_GLOBAL) {
                            stringResource(R.string.override_scope_global)
                        } else {
                            profilesMap[item.scopeProfileId]?.name ?: "#${item.scopeProfileId}"
                        }
                        val typeIcon = when (item.type) {
                            OverrideItem.TYPE_YAML -> Icons.Outlined.Description
                            OverrideItem.TYPE_JSON -> Icons.Outlined.DataObject
                            else -> Icons.Outlined.Code
                        }
                        Card(
                            onClick = {
                                navController.navigate("settings/overrides/edit/${item.id}?type=${item.type}")
                            },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainer,
                            ),
                        ) {
                            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Row(
                                        modifier = Modifier.weight(1f),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Icon(
                                            imageVector = typeIcon,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(22.dp),
                                        )
                                        Spacer(modifier = Modifier.width(12.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = item.name.ifBlank { "${item.type.uppercase()} #${item.id}" },
                                                style = MaterialTheme.typography.titleMedium,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Spacer(modifier = Modifier.height(6.dp))
                                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                OverrideBadge(
                                                    text = item.type.uppercase(),
                                                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                                )
                                                OverrideBadge(
                                                    text = scopeLabel,
                                                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                                if (item.remoteUrl.isNotBlank() && item.autoUpdate) {
                                                    OverrideBadge(
                                                        text = stringResource(R.string.override_auto_update_badge),
                                                        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                                        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                    Switch(
                                        checked = item.enabled,
                                        onCheckedChange = { checked ->
                                            val itemId = item.id
                                            val appContext = context.applicationContext
                                            ServiceTransitions.scope.launch {
                                                try {
                                                    val latest = OverrideManager.get(itemId) ?: return@launch
                                                    OverrideManager.update(latest.copy(enabled = checked))
                                                    withContext(Dispatchers.Main) {
                                                        notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload)
                                                    }
                                                } catch (e: CancellationException) {
                                                    throw e
                                                } catch (err: Throwable) {
                                                    val msg = DiagnosticRedaction.formatThrowable(err)
                                                    withContext(Dispatchers.Main) {
                                                        Toast.makeText(
                                                            appContext,
                                                            msg,
                                                            Toast.LENGTH_LONG,
                                                        ).show()
                                                    }
                                                }
                                            }
                                        },
                                    )
                                }

                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 4.dp),
                                    horizontalArrangement = Arrangement.End,
                                ) {
                                    if (item.type == OverrideItem.TYPE_JS) {
                                        IconButton(onClick = { optionsSheetItem = item }) {
                                            Icon(
                                                Icons.Default.Tune,
                                                contentDescription = stringResource(R.string.override_script_options),
                                                modifier = Modifier.size(20.dp),
                                            )
                                        }
                                    }
                                    if (item.remoteUrl.isNotBlank()) {
                                        val isRefreshing = item.id in refreshingIds
                                        IconButton(
                                            enabled = !isRefreshing,
                                            onClick = {
                                                val itemId = item.id
                                                val itemType = item.type
                                                val remoteUrl = item.remoteUrl
                                                val preferProxy = item.updateViaProxy
                                                if (itemId in refreshingIds) return@IconButton
                                                refreshingIds = refreshingIds + itemId
                                                val appContext = context.applicationContext
                                                ServiceTransitions.scope.launch {
                                                    try {
                                                        val allowProxyFallback = !preferProxy &&
                                                            serviceStatus == Status.Started &&
                                                            (
                                                                Settings.serviceMode == ServiceMode.ROOT_TUN ||
                                                                    Settings.serviceMode == ServiceMode.NORMAL
                                                                )
                                                        val body = fetchRemoteOverrideBody(
                                                            url = remoteUrl,
                                                            preferProxy = preferProxy,
                                                            allowProxyFallback = allowProxyFallback,
                                                        )
                                                        validateRemoteOverrideBody(
                                                            body = body,
                                                            type = itemType,
                                                            emptyMessage = appContext.getString(R.string.override_import_empty),
                                                            tooLargeMessage = appContext.getString(R.string.override_import_too_large),
                                                            htmlErrorMessage = appContext.getString(R.string.override_fetch_failed),
                                                        )
                                                        val latest = OverrideManager.get(itemId) ?: return@launch
                                                        val updated = latest.copy(
                                                            lastUpdated = System.currentTimeMillis(),
                                                        )
                                                        OverrideManager.update(updated, body)
                                                        withContext(Dispatchers.Main) {
                                                            Toast.makeText(appContext, R.string.override_updated, Toast.LENGTH_SHORT).show()
                                                            notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload)
                                                        }
                                                    } catch (e: CancellationException) {
                                                        throw e
                                                    } catch (err: Throwable) {
                                                        val msg = DiagnosticRedaction.formatThrowable(err)
                                                            .ifBlank { appContext.getString(R.string.override_fetch_failed) }
                                                        withContext(Dispatchers.Main) {
                                                            Toast.makeText(
                                                                appContext,
                                                                msg,
                                                                Toast.LENGTH_LONG,
                                                            ).show()
                                                        }
                                                    } finally {
                                                        withContext(Dispatchers.Main) {
                                                            refreshingIds = refreshingIds - itemId
                                                        }
                                                    }
                                                }
                                            },
                                        ) {
                                            if (isRefreshing) {
                                                CircularProgressIndicator(
                                                    modifier = Modifier.size(18.dp),
                                                    strokeWidth = 2.dp,
                                                )
                                            } else {
                                                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(20.dp))
                                            }
                                        }
                                    }
                                    if (index > 0) {
                                        IconButton(
                                            onClick = {
                                                val itemId = item.id
                                                val appContext = context.applicationContext
                                                ServiceTransitions.scope.launch {
                                                    try {
                                                        if (OverrideManager.move(itemId, -1)) {
                                                            withContext(Dispatchers.Main) {
                                                                notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload)
                                                            }
                                                        }
                                                    } catch (e: CancellationException) {
                                                        throw e
                                                    } catch (err: Throwable) {
                                                        withContext(Dispatchers.Main) {
                                                            Toast.makeText(
                                                                appContext,
                                                                err.message ?: err.toString(),
                                                                Toast.LENGTH_LONG,
                                                            ).show()
                                                        }
                                                    }
                                                }
                                            },
                                        ) {
                                            Icon(Icons.Default.ArrowUpward, contentDescription = null, modifier = Modifier.size(20.dp))
                                        }
                                    }
                                    if (index < overrides.lastIndex) {
                                        IconButton(
                                            onClick = {
                                                val itemId = item.id
                                                val appContext = context.applicationContext
                                                ServiceTransitions.scope.launch {
                                                    try {
                                                        if (OverrideManager.move(itemId, +1)) {
                                                            withContext(Dispatchers.Main) {
                                                                notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload)
                                                            }
                                                        }
                                                    } catch (e: CancellationException) {
                                                        throw e
                                                    } catch (err: Throwable) {
                                                        withContext(Dispatchers.Main) {
                                                            Toast.makeText(
                                                                appContext,
                                                                err.message ?: err.toString(),
                                                                Toast.LENGTH_LONG,
                                                            ).show()
                                                        }
                                                    }
                                                }
                                            },
                                        ) {
                                            Icon(Icons.Default.ArrowDownward, contentDescription = null, modifier = Modifier.size(20.dp))
                                        }
                                    }
                                    IconButton(
                                        onClick = {
                                            val appContext = context.applicationContext
                                            ServiceTransitions.scope.launch {
                                                try {
                                                    OverrideManager.delete(item)
                                                    withContext(Dispatchers.Main) {
                                                        notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload)
                                                    }
                                                } catch (e: CancellationException) {
                                                    throw e
                                                } catch (err: Throwable) {
                                                    val msg = DiagnosticRedaction.formatThrowable(err)
                                                    withContext(Dispatchers.Main) {
                                                        Toast.makeText(
                                                            appContext,
                                                            msg,
                                                            Toast.LENGTH_LONG,
                                                        ).show()
                                                    }
                                                }
                                            }
                                        },
                                    ) {
                                        Icon(
                                            Icons.Default.Delete,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showImportSheet) {
        ModalBottomSheet(
            onDismissRequest = { showImportSheet = false },
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = stringResource(R.string.override_import_title),
                    style = MaterialTheme.typography.titleLarge,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 12.dp),
                )
                ListItem(
                    leadingContent = { Icon(Icons.Outlined.Code, contentDescription = null) },
                    headlineContent = { Text(stringResource(R.string.override_import_code)) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable {
                        showImportSheet = false
                        OverrideDraftStore.clear()
                        navController.navigate("settings/overrides/edit/-1?type=js")
                    },
                )
                ListItem(
                    leadingContent = { Icon(Icons.Outlined.Link, contentDescription = null) },
                    headlineContent = { Text(stringResource(R.string.override_import_url)) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable {
                        showImportSheet = false
                        showUrlImportDialog = true
                    },
                )
                ListItem(
                    leadingContent = { Icon(Icons.Outlined.FolderOpen, contentDescription = null) },
                    headlineContent = { Text(stringResource(R.string.override_import_file)) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable {
                        showImportSheet = false
                        filePickerLauncher.launch(arrayOf("*/*"))
                    },
                )
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }

    if (showUrlImportDialog) {
        var urlInput by remember { mutableStateOf("") }
        var useProxy by remember {
            mutableStateOf(
                serviceStatus == Status.Started &&
                    (Settings.serviceMode == ServiceMode.ROOT_TUN || Settings.serviceMode == ServiceMode.NORMAL),
            )
        }
        var errorText by remember { mutableStateOf<String?>(null) }
        var isLoading by remember { mutableStateOf(false) }

        AlertDialog(
            onDismissRequest = {
                if (!isLoading) showUrlImportDialog = false
            },
            title = { Text(stringResource(R.string.override_import_url)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = {
                            urlInput = it
                            errorText = null
                        },
                        label = { Text(stringResource(R.string.override_remote_url)) },
                        placeholder = { Text(stringResource(R.string.override_url_hint)) },
                        singleLine = true,
                        isError = errorText != null,
                        supportingText = errorText?.let { msg -> { Text(msg) } },
                        trailingIcon = {
                            IconButton(
                                enabled = !isLoading,
                                onClick = {
                                    val pasted = clipboardText
                                    if (!pasted.isNullOrEmpty()) {
                                        urlInput = pasted.trim()
                                        errorText = null
                                    }
                                },
                            ) {
                                Icon(
                                    Icons.Outlined.ContentPaste,
                                    contentDescription = stringResource(R.string.override_paste_code),
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !isLoading) { useProxy = !useProxy },
                    ) {
                        Checkbox(
                            checked = useProxy,
                            onCheckedChange = if (isLoading) null else { checked -> useProxy = checked },
                        )
                        Text(
                            text = stringResource(R.string.update_via_proxy),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !isLoading,
                    onClick = {
                        val trimmed = urlInput.trim()
                        if (
                            !trimmed.startsWith("http://", ignoreCase = true) &&
                            !trimmed.startsWith("https://", ignoreCase = true)
                        ) {
                            errorText = context.getString(R.string.override_invalid_url)
                            return@TextButton
                        }
                        isLoading = true
                        errorText = null
                        scope.launch(Dispatchers.IO) {
                            val res = try {
                                val fetched = fetchRemoteOverrideBody(
                                    url = trimmed,
                                    preferProxy = useProxy,
                                    allowProxyFallback = !useProxy &&
                                        serviceStatus == Status.Started &&
                                        (
                                            Settings.serviceMode == ServiceMode.ROOT_TUN ||
                                                Settings.serviceMode == ServiceMode.NORMAL
                                            ),
                                )
                                val detectedType = detectOverrideType(trimmed, fetched)
                                validateRemoteOverrideBody(
                                    body = fetched,
                                    type = detectedType,
                                    emptyMessage = context.getString(R.string.override_import_empty),
                                    tooLargeMessage = context.getString(R.string.override_import_too_large),
                                    htmlErrorMessage = context.getString(R.string.override_fetch_failed),
                                )
                                Result.success(fetched to detectedType)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (err: Throwable) {
                                Result.failure(err)
                            }
                            withContext(Dispatchers.Main) {
                                isLoading = false
                                res.onSuccess { (body, detectedType) ->
                                    val name = extractOverrideNameFromUrl(trimmed)
                                    OverrideDraftStore.put(
                                        OverrideDraft(
                                            name = name,
                                            type = detectedType,
                                            remoteUrl = trimmed,
                                            updateViaProxy = useProxy,
                                            fetchedAtMs = System.currentTimeMillis(),
                                            content = body,
                                        ),
                                    )
                                    showUrlImportDialog = false
                                    navController.navigate("settings/overrides/edit/-1?type=$detectedType")
                                }.onFailure { err ->
                                    errorText = DiagnosticRedaction.formatThrowable(err)
                                }
                            }
                        }
                    },
                ) {
                    if (isLoading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                    }
                    Text(stringResource(R.string.override_import_action))
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !isLoading,
                    onClick = { showUrlImportDialog = false },
                ) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }

    optionsSheetItem?.let { item ->
        ScriptOptionsSheet(
            item = item,
            onDismiss = { optionsSheetItem = null },
            onOptionsUpdated = {
                notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload)
            },
        )
    }
}

@Composable
private fun OverrideBadge(
    text: String,
    containerColor: Color,
    contentColor: Color,
) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = containerColor,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}
