package io.nekohasekai.sfa.compose.screen.settings

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.ClickableText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.AdminPanelSettings
import androidx.compose.material.icons.outlined.AltRoute
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.DeviceHub
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.FilterAlt
import androidx.compose.material.icons.outlined.FilterList
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Lan
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.Loop
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.Route
import androidx.compose.material.icons.outlined.Rule
import androidx.compose.material.icons.outlined.SettingsEthernet
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Straighten
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.VpnKey
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.navigation.NavController
import io.nekohasekai.sfa.R
import io.nekohasekai.sfa.bg.BoxService
import io.nekohasekai.sfa.bg.RootClient
import io.nekohasekai.sfa.bg.RootDaemonController
import io.nekohasekai.sfa.bg.ServiceTransitions
import io.nekohasekai.sfa.compose.base.GlobalEventBus
import io.nekohasekai.sfa.compose.base.UiEvent
import io.nekohasekai.sfa.compose.base.rememberApplyServiceChangeNotifier
import io.nekohasekai.sfa.compose.topbar.LocalScaffoldPadding
import io.nekohasekai.sfa.compose.topbar.OverrideTopBar
import io.nekohasekai.sfa.constant.ServiceMode
import io.nekohasekai.sfa.constant.Status
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.ktx.clipboardText
import io.nekohasekai.sfa.ktx.launchCustomTab
import io.nekohasekai.sfa.override.EffectivePreviewResult
import io.nekohasekai.sfa.override.NeighborMac
import io.nekohasekai.sfa.override.RuntimeConfigHelper
import io.nekohasekai.sfa.override.RuntimeTunInjector
import io.nekohasekai.sfa.override.RuntimeTunParams
import io.nekohasekai.sfa.utils.DiagnosticRedaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServiceSettingsScreen(
    navController: NavController,
    serviceStatus: Status = Status.Stopped,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var isBatteryOptimizationIgnored by remember { mutableStateOf(false) }
    var allowBypass by remember { mutableStateOf(Settings.allowBypass) }
    var runMode by remember { mutableStateOf(Settings.runMode) }
    var coreLogLevel by remember { mutableStateOf(Settings.coreLogLevel) }
    var tunInterfaceName by remember { mutableStateOf(Settings.tunInterfaceName) }
    var tunAddresses by remember { mutableStateOf(Settings.tunAddressesOrdered.joinToString(", ")) }
    var tunStack by remember {
        mutableStateOf(
            when (val saved = Settings.tunStack) {
                "go", "system" -> saved
                else -> ""
            },
        )
    }
    var tunMtu by remember { mutableStateOf(Settings.tunMtu) }
    var tunIpv6 by remember { mutableStateOf(Settings.tunIpv6Enabled) }
    var tunRootBlockIpv6 by remember { mutableStateOf(Settings.tunRootBlockIpv6) }
    var tunTcpMss by remember { mutableStateOf(Settings.tunTcpMss) }
    var tunStrictRoute by remember { mutableStateOf(Settings.tunStrictRoute) }
    var tunBypassPrivate by remember { mutableStateOf(Settings.tunBypassPrivateNetwork) }
    var tunDnsMode by remember { mutableStateOf(Settings.tunDnsMode) }
    var tunDnsAddresses by remember { mutableStateOf(Settings.tunDnsAddressesOrdered.joinToString(", ")) }
    var tunRouteExcludeAddresses by remember { mutableStateOf(Settings.tunRouteExcludeAddressesOrdered.joinToString(", ")) }
    var tunRouteAddresses by remember { mutableStateOf(Settings.tunRouteAddressesOrdered.joinToString(", ")) }
    var tunAutoRedirect by remember { mutableStateOf(Settings.tunAutoRedirect) }
    var tunRootLocalProxy by remember { mutableStateOf(Settings.tunRootLocalProxy) }
    var tunRootBypassDirect by remember { mutableStateOf(Settings.tunRootBypassDirect) }
    var tunMultiQueue by remember { mutableStateOf(Settings.tunMultiQueue) }
    var tunOverrideVpn by remember { mutableStateOf(Settings.tunOverrideAndroidVpn) }
    var tunRootProcessPolicy by remember { mutableStateOf(Settings.tunRootProcessPolicy) }
    var tunInterfaceFilterMode by remember {
        mutableStateOf(
            when (val saved = Settings.tunInterfaceFilterMode) {
                RuntimeTunParams.IFACE_FILTER_ALL,
                RuntimeTunParams.IFACE_FILTER_INCLUDE,
                RuntimeTunParams.IFACE_FILTER_EXCLUDE,
                -> saved
                else -> if (Settings.tunSharedInterfaces.isNotEmpty()) {
                    RuntimeTunParams.IFACE_FILTER_INCLUDE
                } else {
                    RuntimeTunParams.IFACE_FILTER_ALL
                }
            },
        )
    }
    var tunSharedInterfaces by remember { mutableStateOf(Settings.tunSharedInterfaces.sorted().joinToString(", ")) }
    var tunExcludeInterfaces by remember { mutableStateOf(Settings.tunExcludeInterfaces.sorted().joinToString(", ")) }
    var tunMacFilterMode by remember {
        mutableStateOf(
            when (val saved = Settings.tunMacFilterMode) {
                RuntimeTunParams.MAC_FILTER_ALL,
                RuntimeTunParams.MAC_FILTER_INCLUDE,
                RuntimeTunParams.MAC_FILTER_EXCLUDE,
                -> saved
                else -> RuntimeTunParams.MAC_FILTER_ALL
            },
        )
    }
    var tunIncludeMacs by remember { mutableStateOf(Settings.tunIncludeMacAddresses.sorted().joinToString(", ")) }
    var tunExcludeMacs by remember { mutableStateOf(Settings.tunExcludeMacAddresses.sorted().joinToString(", ")) }
    var tunBypassPorts by remember { mutableStateOf(Settings.tunBypassPortsOrdered.joinToString(", ")) }
    var tunLoopbackAddresses by remember { mutableStateOf(Settings.tunLoopbackAddressesOrdered.joinToString(", ")) }
    var tunBypassRuleSets by remember { mutableStateOf(Settings.tunBypassRuleSetTags.sorted().joinToString(", ")) }
    var tunRouteRuleSets by remember { mutableStateOf(Settings.tunRouteRuleSetTags.sorted().joinToString(", ")) }
    var rootBootScript by remember { mutableStateOf(Settings.rootBootScriptEnabled) }
    val isSyncingBootScript by RootDaemonController.isSyncingBootScript.collectAsState()
    var advancedTunExpanded by remember { mutableStateOf(false) }

    var showStackDialog by remember { mutableStateOf(false) }
    var showMtuDialog by remember { mutableStateOf(false) }
    var showLogLevelDialog by remember { mutableStateOf(false) }
    var showTunInterfaceNameDialog by remember { mutableStateOf(false) }
    var showTunAddressesDialog by remember { mutableStateOf(false) }
    var showDnsModeDialog by remember { mutableStateOf(false) }
    var showDnsAddressesDialog by remember { mutableStateOf(false) }
    var showRouteExcludeDialog by remember { mutableStateOf(false) }
    var showRouteIncludeDialog by remember { mutableStateOf(false) }
    var showBypassPortsDialog by remember { mutableStateOf(false) }
    var showLoopbackAddressesDialog by remember { mutableStateOf(false) }
    var showRootPolicyDialog by remember { mutableStateOf(false) }
    var showInterfaceFilterDialog by remember { mutableStateOf(false) }
    var showMacFilterDialog by remember { mutableStateOf(false) }
    var showBypassRuleSetsDialog by remember { mutableStateOf(false) }
    var showRouteRuleSetsDialog by remember { mutableStateOf(false) }
    var showEffectiveConfigDialog by remember { mutableStateOf(false) }
    var effectiveConfigLoading by remember { mutableStateOf(false) }
    var effectivePreview by remember { mutableStateOf<EffectivePreviewResult?>(null) }
    val previewRequestSeq = remember { AtomicLong(0L) }

    var detectedInterfaces by remember { mutableStateOf<List<String>>(emptyList()) }
    var detectedNeighbors by remember { mutableStateOf<List<NeighborMac>>(emptyList()) }
    var detectedRuleSets by remember { mutableStateOf<List<String>>(emptyList()) }
    val isSwitchingMode by ServiceTransitions.isSwitchingMode.collectAsState()

    fun openEffectiveConfigPreview() {
        val reqId = previewRequestSeq.incrementAndGet()
        showEffectiveConfigDialog = true
        effectiveConfigLoading = true
        effectivePreview = null
        val appContext = context.applicationContext
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                RuntimeConfigHelper.compileEffectivePreview(appContext)
            }
            if (previewRequestSeq.get() == reqId) {
                effectivePreview = result
                effectiveConfigLoading = false
            }
        }
    }

    OverrideTopBar {
        TopAppBar(
            title = { Text(stringResource(R.string.service)) },
            navigationIcon = {
                IconButton(onClick = { navController.navigateUp() }) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.content_description_back),
                    )
                }
            },
            actions = {
                IconButton(onClick = { openEffectiveConfigPreview() }) {
                    Icon(
                        imageVector = Icons.Outlined.Code,
                        contentDescription = stringResource(R.string.service_effective_config),
                    )
                }
            },
        )
    }

    LaunchedEffect(showInterfaceFilterDialog) {
        if (showInterfaceFilterDialog) {
            detectedInterfaces = withContext(Dispatchers.IO) {
                RuntimeConfigHelper.discoverNetworkInterfaces()
            }
        }
    }

    LaunchedEffect(showMacFilterDialog) {
        if (showMacFilterDialog) {
            detectedNeighbors = withContext(Dispatchers.IO) {
                RuntimeConfigHelper.discoverNeighborMacAddresses()
            }
        }
    }

    LaunchedEffect(showBypassRuleSetsDialog, showRouteRuleSetsDialog) {
        if (showBypassRuleSetsDialog || showRouteRuleSetsDialog) {
            detectedRuleSets = withContext(Dispatchers.IO) {
                RuntimeConfigHelper.discoverActiveProfileRuleSetTags()
            }
        }
    }

    LaunchedEffect(isSwitchingMode) {
        if (!isSwitchingMode) {
            runMode = Settings.runMode
            rootBootScript = Settings.rootBootScriptEnabled
        }
    }

    LaunchedEffect(isSyncingBootScript) {
        if (!isSyncingBootScript) {
            rootBootScript = Settings.rootBootScriptEnabled
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                tunStack = when (val saved = Settings.tunStack) {
                    "go", "system" -> saved
                    else -> ""
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val notifyApplyChange = rememberApplyServiceChangeNotifier(serviceStatus)

    fun switchRunMode(targetMode: String) {
        if (runMode == targetMode || !ServiceTransitions.tryBeginModeSwitch()) return
        val appContext = context.applicationContext
        // Run on the Application-lived ServiceTransitions.scope so navigating away from Settings
        // mid-switch cannot cancel the transition after stopping the old service.
        ServiceTransitions.scope.launch {
            var modeSwitchEnded = false
            try {
                try {
                    if (targetMode == ServiceMode.ROOT_TUN) {
                        val hasRoot = withTimeoutOrNull(12_000L) {
                            RootClient.checkRootAvailable()
                        } ?: false
                        if (!hasRoot) {
                            withContext(Dispatchers.Main) {
                                Toast.makeText(appContext, R.string.root_access_required, Toast.LENGTH_LONG).show()
                            }
                            return@launch
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val message = DiagnosticRedaction.formatThrowable(e)
                        .ifBlank { appContext.getString(R.string.root_access_required) }
                    withContext(Dispatchers.Main) {
                        Toast.makeText(appContext, message, Toast.LENGTH_LONG).show()
                    }
                    return@launch
                }
                // Re-sample live running state AFTER the potentially 12s root consent check from
                // the services' StateFlows (not the Compose val parameter captured on click).
                val wasRunning = ServiceTransitions.isAnyServiceActive()
                // Synchronously stop the old mode (root daemon + iptables cleanup + libbox CommandServer)
                // and await its completion before starting the target mode.
                val stoppedCleanly = ServiceTransitions.prepareForSwitch(wasRunning)
                if (!stoppedCleanly) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            appContext,
                            R.string.status_stopping,
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    return@launch
                }
                // When leaving ROOT_TUN, remove the Magisk boot script so the next reboot does not
                // force-launch RootTunService and overwrite the user's selected VPN mode.
                if (targetMode != ServiceMode.ROOT_TUN && Settings.rootBootScriptEnabled) {
                    val removeRes = RootDaemonController.syncBootScript(false)
                    if (removeRes.isSuccess) {
                        Settings.rootBootScriptEnabled = false
                    } else {
                        val errMsg = removeRes.exceptionOrNull()?.let(DiagnosticRedaction::formatThrowable)
                            ?.takeIf { it.isNotBlank() } ?: "Failed to remove boot script"
                        withContext(Dispatchers.Main) {
                            Toast.makeText(appContext, errMsg, Toast.LENGTH_LONG).show()
                        }
                        return@launch
                    }
                }
                Settings.runMode = targetMode
                Settings.rebuildServiceMode()
                // Clear isSwitchingMode BEFORE triggering restart so MainActivity.startService0()
                // and BoxService.start() do not see isSwitchingMode == true and drop the restart.
                ServiceTransitions.endModeSwitch()
                modeSwitchEnded = true
                withContext(Dispatchers.Main) {
                    if (targetMode != ServiceMode.ROOT_TUN) {
                        rootBootScript = false
                    }
                    runMode = targetMode
                    if (wasRunning) {
                        if (targetMode == ServiceMode.VPN) {
                            // Always route VPN restarts through Activity-level GlobalEventBus so
                            // MainActivity.prepare() handles consent prompts and prepare() exceptions safely.
                            GlobalEventBus.tryEmit(UiEvent.RequestStartService)
                        } else {
                            BoxService.start()
                        }
                    }
                }
            } finally {
                if (!modeSwitchEnded) {
                    ServiceTransitions.endModeSwitch()
                }
            }
        }
    }
    val requestBatteryOptimizationLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.StartActivityForResult(),
        ) { _ ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val pm = context.getSystemService(PowerManager::class.java)
                isBatteryOptimizationIgnored =
                    pm?.isIgnoringBatteryOptimizations(context.packageName) == true
            }
        }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = context.getSystemService(PowerManager::class.java)
            isBatteryOptimizationIgnored =
                pm?.isIgnoringBatteryOptimizations(context.packageName) == true
        } else {
            isBatteryOptimizationIgnored = true
        }
    }

    val scaffoldPadding = LocalScaffoldPadding.current

    Column(
        modifier =
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .verticalScroll(rememberScrollState())
            .padding(
                top = scaffoldPadding.calculateTopPadding() + 8.dp,
                bottom = scaffoldPadding.calculateBottomPadding() + 8.dp,
            ),
    ) {
        if (!isBatteryOptimizationIgnored && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Card(
                modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                colors =
                CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.5f),
                ),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.BatteryChargingFull,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.padding(end = 12.dp),
                        )
                        Text(
                            stringResource(R.string.background_permission),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                        )
                    }

                    Text(
                        stringResource(R.string.background_permission_description),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.padding(top = 8.dp, bottom = 16.dp),
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        OutlinedButton(
                            onClick = {
                                context.launchCustomTab("https://dontkillmyapp.com/")
                            },
                            modifier = Modifier.padding(end = 8.dp),
                        ) {
                            Text(stringResource(R.string.read_more))
                        }

                        Button(
                            onClick = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                    val intent =
                                        Intent(
                                            android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                            Uri.parse("package:${context.packageName}"),
                                        )
                                    requestBatteryOptimizationLauncher.launch(intent)
                                }
                            },
                        ) {
                            Text(stringResource(R.string.request_background_permission))
                        }
                    }
                }
            }
        }

        // Run Mode Section
        Spacer(modifier = Modifier.height(8.dp))

        ServiceSectionHeader(stringResource(R.string.run_mode))

        val modeSwitchEnabled = !isSwitchingMode && !isSyncingBootScript
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        ) {
            Column(modifier = Modifier.selectableGroup()) {
                val runModeOptions = listOf(
                    Triple(ServiceMode.VPN, R.string.run_mode_vpn, R.string.run_mode_vpn_desc),
                    Triple(ServiceMode.ROOT_TUN, R.string.run_mode_root_tun, R.string.run_mode_root_tun_desc),
                    Triple(ServiceMode.NORMAL, R.string.run_mode_normal, R.string.run_mode_normal_desc),
                )
                runModeOptions.forEachIndexed { index, (mode, titleRes, descRes) ->
                    val shape = cardRowShape(isFirst = index == 0, isLast = index == runModeOptions.lastIndex)
                    val headlineColor = if (modeSwitchEnabled) {
                        Color.Unspecified
                    } else {
                        MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_ALPHA)
                    }
                    val supportingColor = if (modeSwitchEnabled) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = DISABLED_ALPHA)
                    }
                    ListItem(
                        headlineContent = {
                            Text(
                                text = stringResource(titleRes),
                                style = MaterialTheme.typography.bodyLarge,
                                color = headlineColor,
                            )
                        },
                        supportingContent = {
                            Text(
                                text = stringResource(descRes),
                                style = MaterialTheme.typography.bodyMedium,
                                color = supportingColor,
                            )
                        },
                        leadingContent = {
                            RadioButton(
                                selected = runMode == mode,
                                onClick = null,
                                enabled = modeSwitchEnabled,
                            )
                        },
                        modifier = Modifier
                            .clip(shape)
                            .selectable(
                                selected = runMode == mode,
                                enabled = modeSwitchEnabled,
                                role = Role.RadioButton,
                                onClick = { switchRunMode(mode) },
                            ),
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    )
                }
            }
        }

        // TUN & Protection Section (VPN and Root TUN modes)
        if (runMode != ServiceMode.NORMAL) {
            Spacer(modifier = Modifier.height(16.dp))

            ServiceSectionHeader(stringResource(R.string.tun_and_network))

            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            ) {
                Column {
                    ServiceSwitchRow(
                        title = stringResource(R.string.tun_ipv6),
                        subtitle = stringResource(R.string.tun_ipv6_desc),
                        icon = Icons.Outlined.Language,
                        checked = tunIpv6,
                        shape = cardRowShape(isFirst = true, isLast = false),
                        onCheckedChange = { checked ->
                            tunIpv6 = checked
                            ServiceTransitions.scope.launch {
                                Settings.tunIpv6Enabled = checked
                                withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                            }
                        },
                    )
                    AnimatedVisibility(visible = runMode == ServiceMode.ROOT_TUN && !tunIpv6) {
                        ServiceSwitchRow(
                            title = stringResource(R.string.tun_root_block_ipv6),
                            subtitle = stringResource(R.string.tun_root_block_ipv6_desc),
                            icon = Icons.Outlined.Block,
                            checked = tunRootBlockIpv6,
                            onCheckedChange = { checked ->
                                tunRootBlockIpv6 = checked
                                ServiceTransitions.scope.launch {
                                    Settings.tunRootBlockIpv6 = checked
                                    withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                                }
                            },
                        )
                    }
                    AnimatedVisibility(visible = runMode == ServiceMode.ROOT_TUN) {
                        ServiceSwitchRow(
                            title = stringResource(R.string.tun_tcp_mss),
                            subtitle = stringResource(R.string.tun_tcp_mss_desc),
                            icon = Icons.Outlined.SettingsEthernet,
                            checked = tunTcpMss > 0,
                            onCheckedChange = { checked ->
                                val next = if (checked) 1160 else 0
                                tunTcpMss = next
                                ServiceTransitions.scope.launch {
                                    Settings.tunTcpMss = next
                                    withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Restart) }
                                }
                            },
                        )
                    }
                    ServiceSwitchRow(
                        title = stringResource(R.string.tun_strict_route),
                        subtitle = stringResource(R.string.tun_strict_route_desc),
                        icon = Icons.Outlined.Shield,
                        checked = tunStrictRoute,
                        onCheckedChange = { checked ->
                            tunStrictRoute = checked
                            ServiceTransitions.scope.launch {
                                Settings.tunStrictRoute = checked
                                withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                            }
                        },
                    )
                    ServiceSwitchRow(
                        title = stringResource(R.string.tun_bypass_private),
                        subtitle = stringResource(R.string.tun_bypass_private_desc),
                        icon = Icons.Outlined.Home,
                        checked = tunBypassPrivate,
                        shape = cardRowShape(isFirst = false, isLast = true),
                        onCheckedChange = { checked ->
                            tunBypassPrivate = checked
                            ServiceTransitions.scope.launch {
                                Settings.tunBypassPrivateNetwork = checked
                                withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                            }
                        },
                    )
                }
            }
        }

        // Root TUN Section
        if (runMode == ServiceMode.ROOT_TUN) {
            Spacer(modifier = Modifier.height(16.dp))

            ServiceSectionHeader(stringResource(R.string.root_tun_advanced))

            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            ) {
                Column {
                    ServiceSwitchRow(
                        title = stringResource(R.string.tun_auto_redirect),
                        subtitle = stringResource(R.string.tun_auto_redirect_desc),
                        icon = Icons.Outlined.AltRoute,
                        checked = tunAutoRedirect,
                        shape = cardRowShape(isFirst = true, isLast = false),
                        onCheckedChange = { checked ->
                            tunAutoRedirect = checked
                            ServiceTransitions.scope.launch {
                                Settings.tunAutoRedirect = checked
                                withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                            }
                        },
                    )
                    ServiceSwitchRow(
                        title = stringResource(R.string.tun_root_bypass_direct),
                        subtitle = stringResource(R.string.tun_root_bypass_direct_desc),
                        icon = Icons.Outlined.Bolt,
                        checked = tunRootBypassDirect,
                        enabled = tunAutoRedirect,
                        onCheckedChange = { checked ->
                            tunRootBypassDirect = checked
                            ServiceTransitions.scope.launch {
                                Settings.tunRootBypassDirect = checked
                                withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                            }
                        },
                    )
                    ServiceSwitchRow(
                        title = stringResource(R.string.tun_root_local_proxy),
                        subtitle = stringResource(R.string.tun_root_local_proxy_desc),
                        icon = Icons.Outlined.Lan,
                        checked = tunRootLocalProxy,
                        onCheckedChange = { checked ->
                            tunRootLocalProxy = checked
                            ServiceTransitions.scope.launch {
                                Settings.tunRootLocalProxy = checked
                                withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                            }
                        },
                    )
                    ServiceSwitchRow(
                        title = stringResource(R.string.tun_override_android_vpn),
                        subtitle = stringResource(R.string.tun_override_android_vpn_desc),
                        icon = Icons.Outlined.VpnKey,
                        checked = tunOverrideVpn,
                        onCheckedChange = { checked ->
                            tunOverrideVpn = checked
                            ServiceTransitions.scope.launch {
                                Settings.tunOverrideAndroidVpn = checked
                                withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                            }
                        },
                    )
                    ServiceSwitchRow(
                        title = stringResource(R.string.root_boot_script),
                        subtitle = stringResource(R.string.root_boot_script_desc),
                        icon = Icons.Outlined.PowerSettingsNew,
                        checked = rootBootScript,
                        enabled = !isSyncingBootScript && !isSwitchingMode,
                        shape = cardRowShape(isFirst = false, isLast = true),
                        onCheckedChange = { checked ->
                            if (isSyncingBootScript || isSwitchingMode) return@ServiceSwitchRow
                            val appContext = context.applicationContext
                            // Run on ServiceTransitions.scope so backing out mid-su never leaves
                            // the Magisk boot script out-of-sync with Settings.rootBootScriptEnabled.
                            ServiceTransitions.scope.launch {
                                val res = RootDaemonController.syncBootScript(checked)
                                if (res.isSuccess) {
                                    if (checked && Settings.runMode != ServiceMode.ROOT_TUN) {
                                        // Mode changed away from ROOT_TUN while sync was in flight; clean up.
                                        val cleanupRes = RootDaemonController.syncBootScript(false)
                                        if (cleanupRes.isSuccess) {
                                            Settings.rootBootScriptEnabled = false
                                            withContext(Dispatchers.Main) { rootBootScript = false }
                                        } else {
                                            Settings.rootBootScriptEnabled = true
                                            val errMsg = cleanupRes.exceptionOrNull()?.let(DiagnosticRedaction::formatThrowable)
                                                ?.takeIf { it.isNotBlank() } ?: "Failed to remove boot script"
                                            withContext(Dispatchers.Main) {
                                                rootBootScript = true
                                                Toast.makeText(appContext, errMsg, Toast.LENGTH_LONG).show()
                                            }
                                        }
                                    } else {
                                        Settings.rootBootScriptEnabled = checked
                                        withContext(Dispatchers.Main) {
                                            rootBootScript = checked
                                        }
                                    }
                                } else {
                                    val errText = res.exceptionOrNull()
                                        ?.let { DiagnosticRedaction.formatThrowable(it) }
                                        ?: "Failed"
                                    withContext(Dispatchers.Main) {
                                        Toast.makeText(
                                            appContext,
                                            errText,
                                            Toast.LENGTH_LONG,
                                        ).show()
                                    }
                                }
                            }
                        },
                    )
                }
            }
        }

        // Logging & Tuning Section (available across all run modes)
        Spacer(modifier = Modifier.height(16.dp))

        ServiceSectionHeader(stringResource(R.string.service_section_logging_tuning))

        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        ) {
            Column {
                ServiceOptionRow(
                    title = stringResource(R.string.core_log_level),
                    subtitle = when (coreLogLevel) {
                        "disabled" -> stringResource(R.string.tuning_disabled)
                        "trace", "debug", "info", "warn", "error" -> coreLogLevel
                        else -> stringResource(R.string.tuning_follow_profile)
                    },
                    icon = Icons.Outlined.Description,
                    shape = cardRowShape(isFirst = true, isLast = false),
                    onClick = { showLogLevelDialog = true },
                )
                ServiceOptionRow(
                    title = stringResource(R.string.network_tuning),
                    subtitle = stringResource(R.string.network_tuning_desc),
                    icon = Icons.Outlined.Tune,
                    trailingContent = {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    shape = cardRowShape(isFirst = false, isLast = true),
                    onClick = { navController.navigate("settings/network_tuning") },
                )
            }
        }

        // Advanced TUN Parameters Section (Collapsible; VPN and Root TUN modes)
        if (runMode != ServiceMode.NORMAL) {
            val isRootTun = runMode == ServiceMode.ROOT_TUN
            val advancedModifiedCount = remember(
                isRootTun,
                tunAutoRedirect,
                tunStack,
                tunMtu,
                tunAddresses,
                tunDnsMode,
                tunDnsAddresses,
                tunRouteExcludeAddresses,
                tunRouteAddresses,
                tunBypassPorts,
                tunMultiQueue,
                tunInterfaceName,
                tunRootProcessPolicy,
                tunInterfaceFilterMode,
                tunMacFilterMode,
                tunLoopbackAddresses,
                tunBypassRuleSets,
                tunRouteRuleSets,
            ) {
                var count = 0
                if (tunStack.isNotEmpty()) count++
                if (tunMtu > 0) count++
                if (tunAddresses.isNotBlank()) count++
                if (tunDnsMode.isNotEmpty()) count++
                if (tunDnsMode != "disabled" && tunDnsAddresses.isNotBlank()) count++
                if (tunRouteExcludeAddresses.isNotBlank()) count++
                if (tunRouteAddresses.isNotBlank()) count++
                if (tunBypassPorts.isNotBlank()) count++
                if (isRootTun) {
                    if (tunMultiQueue && tunStack != "system") count++
                    if (tunInterfaceName.isNotBlank()) count++
                    if (tunRootProcessPolicy != RuntimeTunParams.ROOT_POLICY_INCLUDE) count++
                    if (tunInterfaceFilterMode != RuntimeTunParams.IFACE_FILTER_ALL) count++
                    if (tunAutoRedirect && tunMacFilterMode != RuntimeTunParams.MAC_FILTER_ALL) count++
                    if (tunAutoRedirect && tunLoopbackAddresses.isNotBlank()) count++
                    if (tunBypassRuleSets.isNotBlank()) count++
                    if (tunRouteRuleSets.isNotBlank()) count++
                }
                count
            }

            Spacer(modifier = Modifier.height(16.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { advancedTunExpanded = !advancedTunExpanded }
                    .padding(horizontal = 32.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.service_section_advanced_tun),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f),
                )
                if (advancedModifiedCount > 0) {
                    Text(
                        text = stringResource(R.string.service_advanced_tun_modified, advancedModifiedCount),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                }
                Icon(
                    imageVector = if (advancedTunExpanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
            }

            AnimatedVisibility(visible = advancedTunExpanded) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                ) {
                    Column {
                        ServiceOptionRow(
                            title = stringResource(R.string.tun_stack),
                            subtitle = when (tunStack) {
                                "go" -> stringResource(R.string.tun_stack_go)
                                "system" -> stringResource(R.string.tun_stack_system)
                                else -> stringResource(R.string.tun_stack_auto)
                            },
                            icon = Icons.Outlined.Layers,
                            shape = cardRowShape(isFirst = true, isLast = false),
                            onClick = { showStackDialog = true },
                        )
                        ServiceOptionRow(
                            title = stringResource(R.string.tun_mtu),
                            subtitle = if (tunMtu > 0) tunMtu.toString() else stringResource(R.string.tun_mtu_auto),
                            icon = Icons.Outlined.Straighten,
                            onClick = { showMtuDialog = true },
                        )
                        ServiceOptionRow(
                            title = stringResource(R.string.tun_addresses),
                            subtitle = tunAddresses.ifBlank { stringResource(R.string.tuning_follow_profile) },
                            icon = Icons.Outlined.Hub,
                            onClick = { showTunAddressesDialog = true },
                        )
                        ServiceOptionRow(
                            title = stringResource(R.string.tun_dns_mode),
                            subtitle = when (tunDnsMode) {
                                "hijack" -> stringResource(R.string.tun_dns_mode_hijack)
                                "native" -> stringResource(R.string.tun_dns_mode_native)
                                "disabled" -> stringResource(R.string.tun_dns_mode_disabled)
                                else -> stringResource(R.string.tuning_follow_profile)
                            },
                            icon = Icons.Outlined.Dns,
                            onClick = { showDnsModeDialog = true },
                        )
                        AnimatedVisibility(visible = tunDnsMode != "disabled") {
                            ServiceOptionRow(
                                title = stringResource(R.string.tun_dns_addresses),
                                subtitle = tunDnsAddresses.ifBlank { stringResource(R.string.tuning_follow_profile) },
                                icon = Icons.Outlined.Dns,
                                onClick = { showDnsAddressesDialog = true },
                            )
                        }
                        ServiceOptionRow(
                            title = stringResource(R.string.tun_route_exclude_addresses),
                            subtitle = tunRouteExcludeAddresses.ifBlank { stringResource(R.string.tun_not_set) },
                            icon = Icons.Outlined.FilterAlt,
                            onClick = { showRouteExcludeDialog = true },
                        )
                        ServiceOptionRow(
                            title = stringResource(R.string.tun_route_addresses),
                            subtitle = tunRouteAddresses.ifBlank { stringResource(R.string.tuning_follow_profile) },
                            icon = Icons.Outlined.Route,
                            onClick = { showRouteIncludeDialog = true },
                        )
                        ServiceOptionRow(
                            title = stringResource(R.string.tun_bypass_ports),
                            subtitle = tunBypassPorts.ifBlank { stringResource(R.string.tun_not_set) },
                            icon = Icons.Outlined.FilterList,
                            shape = cardRowShape(isFirst = false, isLast = !isRootTun),
                            onClick = { showBypassPortsDialog = true },
                        )
                        if (isRootTun) {
                            ServiceSwitchRow(
                                title = stringResource(R.string.tun_multi_queue),
                                subtitle = stringResource(R.string.tun_multi_queue_desc),
                                icon = Icons.Outlined.Speed,
                                checked = tunMultiQueue && tunStack != "system",
                                enabled = tunStack != "system",
                                onCheckedChange = { checked ->
                                    tunMultiQueue = checked
                                    ServiceTransitions.scope.launch {
                                        Settings.tunMultiQueue = checked
                                        withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                                    }
                                },
                            )
                            ServiceOptionRow(
                                title = stringResource(R.string.tun_interface_name),
                                subtitle = tunInterfaceName.ifBlank { stringResource(R.string.tun_interface_name_auto) },
                                icon = Icons.Outlined.SettingsEthernet,
                                onClick = { showTunInterfaceNameDialog = true },
                            )
                            ServiceOptionRow(
                                title = stringResource(R.string.tun_root_process_policy),
                                subtitle = when (tunRootProcessPolicy) {
                                    RuntimeTunParams.ROOT_POLICY_DEFAULT -> stringResource(R.string.tun_root_policy_default)
                                    RuntimeTunParams.ROOT_POLICY_EXCLUDE -> stringResource(R.string.tun_root_policy_exclude)
                                    else -> stringResource(R.string.tun_root_policy_include)
                                },
                                icon = Icons.Outlined.AdminPanelSettings,
                                onClick = { showRootPolicyDialog = true },
                            )
                            val interfaceFilterSummary = when (tunInterfaceFilterMode) {
                                RuntimeTunParams.IFACE_FILTER_INCLUDE -> {
                                    if (tunSharedInterfaces.isBlank()) {
                                        stringResource(R.string.tun_interface_filter_local_only_short)
                                    } else {
                                        "${stringResource(R.string.tun_interface_filter_include_short)}: $tunSharedInterfaces"
                                    }
                                }
                                RuntimeTunParams.IFACE_FILTER_EXCLUDE -> {
                                    val prefix = stringResource(R.string.tun_interface_filter_exclude_short)
                                    if (tunExcludeInterfaces.isBlank()) prefix else "$prefix: $tunExcludeInterfaces"
                                }
                                else -> stringResource(R.string.tun_interface_filter_all)
                            }
                            ServiceOptionRow(
                                title = stringResource(R.string.tun_interface_filter),
                                subtitle = interfaceFilterSummary,
                                icon = Icons.Outlined.DeviceHub,
                                onClick = { showInterfaceFilterDialog = true },
                            )
                            val macFilterSummary = when {
                                !tunAutoRedirect -> stringResource(R.string.tun_mac_filter_requires_auto_redirect)
                                tunMacFilterMode == RuntimeTunParams.MAC_FILTER_INCLUDE && tunIncludeMacs.isNotBlank() ->
                                    "${stringResource(R.string.tun_mac_filter_include_short)}: $tunIncludeMacs"
                                tunMacFilterMode == RuntimeTunParams.MAC_FILTER_EXCLUDE && tunExcludeMacs.isNotBlank() ->
                                    "${stringResource(R.string.tun_mac_filter_exclude_short)}: $tunExcludeMacs"
                                else -> stringResource(R.string.tun_mac_filter_all)
                            }
                            ServiceOptionRow(
                                title = stringResource(R.string.tun_mac_filter),
                                subtitle = macFilterSummary,
                                icon = Icons.Outlined.Devices,
                                enabled = tunAutoRedirect,
                                onClick = { showMacFilterDialog = true },
                            )
                            ServiceOptionRow(
                                title = stringResource(R.string.tun_loopback_addresses),
                                subtitle = if (!tunAutoRedirect) {
                                    stringResource(R.string.tun_mac_filter_requires_auto_redirect)
                                } else {
                                    tunLoopbackAddresses.ifBlank { stringResource(R.string.tun_not_set) }
                                },
                                icon = Icons.Outlined.Loop,
                                enabled = tunAutoRedirect,
                                onClick = { showLoopbackAddressesDialog = true },
                            )
                            ServiceOptionRow(
                                title = stringResource(R.string.tun_bypass_rule_sets),
                                subtitle = tunBypassRuleSets.ifBlank { stringResource(R.string.tun_not_set) },
                                icon = Icons.Outlined.Rule,
                                onClick = { showBypassRuleSetsDialog = true },
                            )
                            ServiceOptionRow(
                                title = stringResource(R.string.tun_route_rule_sets),
                                subtitle = tunRouteRuleSets.ifBlank { stringResource(R.string.tun_not_set) },
                                icon = Icons.Outlined.Rule,
                                shape = cardRowShape(isFirst = false, isLast = true),
                                onClick = { showRouteRuleSetsDialog = true },
                            )
                        }
                    }
                }
            }
        }

        // VPN Section (only applicable in Android VpnService mode)
        if (runMode == ServiceMode.VPN) {
            Spacer(modifier = Modifier.height(16.dp))

            Text(
                text = "VPN",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 32.dp, vertical = 8.dp),
            )

            Card(
                modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                colors =
                CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
            ) {
                val descriptionText = stringResource(R.string.allow_bypass_description)
                val linkText = stringResource(R.string.android_documentation)
                val linkColor = MaterialTheme.colorScheme.primary
                val textColor = MaterialTheme.colorScheme.onSurfaceVariant
                val textStyle = MaterialTheme.typography.bodyMedium

                ListItem(
                    headlineContent = {
                        Text(
                            stringResource(R.string.allow_bypass),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    },
                    supportingContent = {
                        val annotatedString = buildAnnotatedString {
                            withStyle(SpanStyle(color = textColor)) {
                                append(descriptionText)
                            }
                            append("\n\n")
                            pushStringAnnotation(tag = "URL", annotation = ALLOW_BYPASS_DOC_URL)
                            withStyle(
                                SpanStyle(
                                    color = linkColor,
                                    textDecoration = TextDecoration.Underline,
                                ),
                            ) {
                                append(linkText)
                            }
                            pop()
                        }
                        ClickableText(
                            text = annotatedString,
                            style = textStyle,
                            modifier = Modifier.padding(top = 4.dp),
                            onClick = { offset ->
                                annotatedString.getStringAnnotations(
                                    tag = "URL",
                                    start = offset,
                                    end = offset,
                                ).firstOrNull()?.let {
                                    context.launchCustomTab(it.item)
                                }
                            },
                        )
                    },
                    trailingContent = {
                        Switch(
                            checked = allowBypass,
                            onCheckedChange = { checked ->
                                allowBypass = checked
                                ServiceTransitions.scope.launch {
                                    Settings.allowBypass = checked
                                    withContext(Dispatchers.Main) {
                                        notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload)
                                    }
                                }
                            },
                        )
                    },
                    modifier = Modifier.clip(RoundedCornerShape(12.dp)),
                    colors =
                    ListItemDefaults.colors(
                        containerColor = Color.Transparent,
                    ),
                )
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
    }

    if (showStackDialog) {
        val options = listOf(
            "" to stringResource(R.string.tun_stack_auto),
            "go" to stringResource(R.string.tun_stack_go),
            "system" to stringResource(R.string.tun_stack_system),
        )
        ServiceRadioChoiceDialog(
            title = stringResource(R.string.tun_stack),
            options = options,
            selectedValue = tunStack,
            onSelect = { value ->
                tunStack = value
                showStackDialog = false
                ServiceTransitions.scope.launch {
                    Settings.tunStack = value
                    withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                }
            },
            onDismiss = { showStackDialog = false },
        )
    }

    if (showMtuDialog) {
        val presets = listOf(0, 1500, 1400, 1280)
        var selectedPreset by remember(showMtuDialog, tunMtu) { mutableStateOf(if (tunMtu in presets) tunMtu else -1) }
        var mtuInput by remember(showMtuDialog, tunMtu) { mutableStateOf(if (tunMtu > 0) tunMtu.toString() else "") }
        AlertDialog(
            onDismissRequest = { showMtuDialog = false },
            title = { Text(stringResource(R.string.tun_mtu)) },
            text = {
                Column(modifier = Modifier.selectableGroup()) {
                    presets.forEach { preset ->
                        val label = if (preset == 0) stringResource(R.string.tun_mtu_auto) else preset.toString()
                        DialogRadioRow(
                            label = label,
                            selected = selectedPreset == preset,
                            onClick = {
                                selectedPreset = preset
                                if (preset > 0) {
                                    mtuInput = preset.toString()
                                }
                            },
                        )
                    }
                    DialogRadioRow(
                        label = stringResource(R.string.tun_mtu_custom),
                        selected = selectedPreset == -1,
                        onClick = { selectedPreset = -1 },
                    )
                    if (selectedPreset == -1) {
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedTextField(
                            value = mtuInput,
                            onValueChange = { mtuInput = it.filter { ch -> ch.isDigit() } },
                            label = { Text("MTU (1280–65535)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val parsed = if (selectedPreset >= 0) {
                            selectedPreset
                        } else {
                            val custom = mtuInput.toIntOrNull()
                            if (custom == null || custom !in 1280..65535) {
                                Toast.makeText(context, R.string.tun_mtu_invalid, Toast.LENGTH_SHORT).show()
                                return@TextButton
                            }
                            custom
                        }
                        tunMtu = parsed
                        showMtuDialog = false
                        ServiceTransitions.scope.launch {
                            Settings.tunMtu = parsed
                            withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                        }
                    },
                ) {
                    Text(stringResource(R.string.ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { showMtuDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (showLogLevelDialog) {
        val options = listOf(
            "" to stringResource(R.string.tuning_follow_profile),
            "trace" to "trace",
            "debug" to "debug",
            "info" to "info",
            "warn" to "warn",
            "error" to "error",
            "disabled" to stringResource(R.string.tuning_disabled),
        )
        ServiceRadioChoiceDialog(
            title = stringResource(R.string.core_log_level),
            options = options,
            selectedValue = coreLogLevel,
            onSelect = { value ->
                coreLogLevel = value
                showLogLevelDialog = false
                ServiceTransitions.scope.launch {
                    Settings.coreLogLevel = value
                    withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                }
            },
            onDismiss = { showLogLevelDialog = false },
        )
    }

    if (showTunInterfaceNameDialog) {
        var input by remember(showTunInterfaceNameDialog, tunInterfaceName) { mutableStateOf(tunInterfaceName) }
        AlertDialog(
            onDismissRequest = { showTunInterfaceNameDialog = false },
            title = { Text(stringResource(R.string.tun_interface_name)) },
            text = {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    placeholder = { Text(stringResource(R.string.tun_interface_name_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val trimmed = input.trim()
                        if (trimmed.isNotEmpty() && !RuntimeTunInjector.isValidInterfaceName(trimmed)) {
                            Toast.makeText(context, R.string.tun_interface_name_invalid, Toast.LENGTH_SHORT).show()
                            return@TextButton
                        }
                        tunInterfaceName = trimmed
                        showTunInterfaceNameDialog = false
                        ServiceTransitions.scope.launch {
                            Settings.tunInterfaceName = trimmed
                            withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                        }
                    },
                ) {
                    Text(stringResource(R.string.ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { showTunInterfaceNameDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (showTunAddressesDialog) {
        var input by remember(showTunAddressesDialog, tunAddresses) { mutableStateOf(tunAddresses) }
        AlertDialog(
            onDismissRequest = { showTunAddressesDialog = false },
            title = { Text(stringResource(R.string.tun_addresses)) },
            text = {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    placeholder = { Text(stringResource(R.string.tun_addresses_hint)) },
                    singleLine = false,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val items = parseCommaOrLineTokens(input)
                        val invalid = items.firstOrNull { !RuntimeTunInjector.isValidTunAddress(it) }
                        if (invalid != null) {
                            Toast.makeText(
                                context,
                                context.getString(R.string.tun_address_invalid, invalid),
                                Toast.LENGTH_SHORT,
                            ).show()
                            return@TextButton
                        }
                        tunAddresses = items.joinToString(", ")
                        showTunAddressesDialog = false
                        ServiceTransitions.scope.launch {
                            Settings.tunAddressesOrdered = items
                            withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                        }
                    },
                ) {
                    Text(stringResource(R.string.ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { showTunAddressesDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (showDnsModeDialog) {
        val options = listOf(
            "" to stringResource(R.string.tuning_follow_profile),
            "hijack" to stringResource(R.string.tun_dns_mode_hijack),
            "native" to stringResource(R.string.tun_dns_mode_native),
            "disabled" to stringResource(R.string.tun_dns_mode_disabled),
        )
        ServiceRadioChoiceDialog(
            title = stringResource(R.string.tun_dns_mode),
            options = options,
            selectedValue = tunDnsMode,
            onSelect = { value ->
                tunDnsMode = value
                showDnsModeDialog = false
                ServiceTransitions.scope.launch {
                    Settings.tunDnsMode = value
                    withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                }
            },
            onDismiss = { showDnsModeDialog = false },
        )
    }

    if (showDnsAddressesDialog) {
        var input by remember(showDnsAddressesDialog, tunDnsAddresses) { mutableStateOf(tunDnsAddresses) }
        AlertDialog(
            onDismissRequest = { showDnsAddressesDialog = false },
            title = { Text(stringResource(R.string.tun_dns_addresses)) },
            text = {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    placeholder = { Text(stringResource(R.string.tun_dns_addresses_hint)) },
                    singleLine = false,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val items = parseCommaOrLineTokens(input)
                        val invalid = items.firstOrNull { !RuntimeTunInjector.isValidDnsAddress(it) }
                        if (invalid != null) {
                            Toast.makeText(
                                context,
                                context.getString(R.string.tun_dns_addresses_invalid, invalid),
                                Toast.LENGTH_SHORT,
                            ).show()
                            return@TextButton
                        }
                        tunDnsAddresses = items.joinToString(", ")
                        showDnsAddressesDialog = false
                        ServiceTransitions.scope.launch {
                            Settings.tunDnsAddressesOrdered = items
                            withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                        }
                    },
                ) {
                    Text(stringResource(R.string.ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { showDnsAddressesDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (showRouteExcludeDialog) {
        var input by remember(showRouteExcludeDialog, tunRouteExcludeAddresses) { mutableStateOf(tunRouteExcludeAddresses) }
        AlertDialog(
            onDismissRequest = { showRouteExcludeDialog = false },
            title = { Text(stringResource(R.string.tun_route_exclude_addresses)) },
            text = {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    placeholder = { Text(stringResource(R.string.tun_route_exclude_addresses_hint)) },
                    singleLine = false,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val items = parseCommaOrLineTokens(input)
                        val invalid = items.firstOrNull { !RuntimeTunInjector.isValidRouteExcludeAddress(it) }
                        if (invalid != null) {
                            Toast.makeText(
                                context,
                                context.getString(R.string.tun_cidr_invalid, invalid),
                                Toast.LENGTH_SHORT,
                            ).show()
                            return@TextButton
                        }
                        tunRouteExcludeAddresses = items.joinToString(", ")
                        showRouteExcludeDialog = false
                        ServiceTransitions.scope.launch {
                            Settings.tunRouteExcludeAddressesOrdered = items
                            withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                        }
                    },
                ) {
                    Text(stringResource(R.string.ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { showRouteExcludeDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (showRouteIncludeDialog) {
        var input by remember(showRouteIncludeDialog, tunRouteAddresses) { mutableStateOf(tunRouteAddresses) }
        AlertDialog(
            onDismissRequest = { showRouteIncludeDialog = false },
            title = { Text(stringResource(R.string.tun_route_addresses)) },
            text = {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    placeholder = { Text(stringResource(R.string.tun_route_addresses_hint)) },
                    singleLine = false,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val items = parseCommaOrLineTokens(input)
                        val invalid = items.firstOrNull { !RuntimeTunInjector.isValidRouteAddress(it) }
                        if (invalid != null) {
                            Toast.makeText(
                                context,
                                context.getString(R.string.tun_cidr_invalid, invalid),
                                Toast.LENGTH_SHORT,
                            ).show()
                            return@TextButton
                        }
                        tunRouteAddresses = items.joinToString(", ")
                        showRouteIncludeDialog = false
                        ServiceTransitions.scope.launch {
                            Settings.tunRouteAddressesOrdered = items
                            withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                        }
                    },
                ) {
                    Text(stringResource(R.string.ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { showRouteIncludeDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (showRootPolicyDialog) {
        val options = listOf(
            RuntimeTunParams.ROOT_POLICY_INCLUDE to stringResource(R.string.tun_root_policy_include),
            RuntimeTunParams.ROOT_POLICY_DEFAULT to stringResource(R.string.tun_root_policy_default),
            RuntimeTunParams.ROOT_POLICY_EXCLUDE to stringResource(R.string.tun_root_policy_exclude),
        )
        ServiceRadioChoiceDialog(
            title = stringResource(R.string.tun_root_process_policy),
            options = options,
            selectedValue = tunRootProcessPolicy,
            onSelect = { value ->
                tunRootProcessPolicy = value
                showRootPolicyDialog = false
                ServiceTransitions.scope.launch {
                    Settings.tunRootProcessPolicy = value
                    withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                }
            },
            onDismiss = { showRootPolicyDialog = false },
        )
    }

    if (showBypassPortsDialog) {
        var input by remember(showBypassPortsDialog, tunBypassPorts) { mutableStateOf(tunBypassPorts) }
        AlertDialog(
            onDismissRequest = { showBypassPortsDialog = false },
            title = { Text(stringResource(R.string.tun_bypass_ports)) },
            text = {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    placeholder = { Text(stringResource(R.string.tun_bypass_ports_hint)) },
                    singleLine = false,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val rawTokens = parseCommaOrLineTokens(input)
                        val invalid = rawTokens.firstOrNull { !RuntimeTunInjector.isValidBypassPortToken(it) }
                        if (invalid != null) {
                            Toast.makeText(
                                context,
                                context.getString(R.string.tun_bypass_ports_invalid, invalid),
                                Toast.LENGTH_SHORT,
                            ).show()
                            return@TextButton
                        }
                        val normalized = rawTokens.mapNotNull(RuntimeTunInjector::normalizeBypassPortToken).distinct()
                        tunBypassPorts = normalized.joinToString(", ")
                        showBypassPortsDialog = false
                        ServiceTransitions.scope.launch {
                            Settings.tunBypassPortsOrdered = normalized
                            withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                        }
                    },
                ) {
                    Text(stringResource(R.string.ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { showBypassPortsDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (showLoopbackAddressesDialog) {
        var input by remember(showLoopbackAddressesDialog, tunLoopbackAddresses) { mutableStateOf(tunLoopbackAddresses) }
        AlertDialog(
            onDismissRequest = { showLoopbackAddressesDialog = false },
            title = { Text(stringResource(R.string.tun_loopback_addresses)) },
            text = {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    placeholder = { Text(stringResource(R.string.tun_loopback_addresses_hint)) },
                    singleLine = false,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val items = parseCommaOrLineTokens(input)
                        val invalid = items.firstOrNull { !RuntimeTunInjector.isValidLoopbackAddress(it) }
                        if (invalid != null) {
                            Toast.makeText(
                                context,
                                context.getString(R.string.tun_loopback_address_invalid, invalid),
                                Toast.LENGTH_SHORT,
                            ).show()
                            return@TextButton
                        }
                        tunLoopbackAddresses = items.joinToString(", ")
                        showLoopbackAddressesDialog = false
                        ServiceTransitions.scope.launch {
                            Settings.tunLoopbackAddressesOrdered = items
                            withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                        }
                    },
                ) {
                    Text(stringResource(R.string.ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { showLoopbackAddressesDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (showInterfaceFilterDialog) {
        val localOnlyChoice = "local_only"
        var selectedMode by remember(showInterfaceFilterDialog, tunInterfaceFilterMode, tunSharedInterfaces) {
            mutableStateOf(
                if (tunInterfaceFilterMode == RuntimeTunParams.IFACE_FILTER_INCLUDE && tunSharedInterfaces.isBlank()) {
                    localOnlyChoice
                } else {
                    tunInterfaceFilterMode
                },
            )
        }
        var includeInput by remember(showInterfaceFilterDialog, tunSharedInterfaces) {
            mutableStateOf(tunSharedInterfaces)
        }
        var excludeInput by remember(showInterfaceFilterDialog, tunExcludeInterfaces) {
            mutableStateOf(tunExcludeInterfaces)
        }
        val activeInput = if (selectedMode == RuntimeTunParams.IFACE_FILTER_EXCLUDE) excludeInput else includeInput
        val activeTokens = parseCommaOrLineTokens(activeInput)
        val modes = listOf(
            RuntimeTunParams.IFACE_FILTER_ALL to stringResource(R.string.tun_interface_filter_all),
            localOnlyChoice to stringResource(R.string.tun_interface_filter_local_only),
            RuntimeTunParams.IFACE_FILTER_INCLUDE to stringResource(R.string.tun_interface_filter_include),
            RuntimeTunParams.IFACE_FILTER_EXCLUDE to stringResource(R.string.tun_interface_filter_exclude),
        )
        AlertDialog(
            onDismissRequest = { showInterfaceFilterDialog = false },
            title = { Text(stringResource(R.string.tun_interface_filter)) },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Column(modifier = Modifier.selectableGroup()) {
                        modes.forEach { (mode, label) ->
                            DialogRadioRow(
                                label = label,
                                selected = selectedMode == mode,
                                onClick = { selectedMode = mode },
                            )
                        }
                    }
                    if (selectedMode != RuntimeTunParams.IFACE_FILTER_ALL && selectedMode != localOnlyChoice) {
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedTextField(
                            value = activeInput,
                            onValueChange = { next ->
                                if (selectedMode == RuntimeTunParams.IFACE_FILTER_EXCLUDE) {
                                    excludeInput = next
                                } else {
                                    includeInput = next
                                }
                            },
                            placeholder = { Text(stringResource(R.string.tun_interface_filter_hint)) },
                            singleLine = false,
                            maxLines = 3,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (detectedInterfaces.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = stringResource(R.string.tun_interface_detected),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            detectedInterfaces.forEach { iface ->
                                val checked = iface in activeTokens
                                val roleLabel = when (RuntimeConfigHelper.classifyInterfaceRole(iface)) {
                                    RuntimeConfigHelper.InterfaceRole.LOCAL -> stringResource(R.string.tun_interface_role_local)
                                    RuntimeConfigHelper.InterfaceRole.HOTSPOT -> stringResource(R.string.tun_interface_role_hotspot)
                                    RuntimeConfigHelper.InterfaceRole.USB_TETHER -> stringResource(R.string.tun_interface_role_usb)
                                    RuntimeConfigHelper.InterfaceRole.WIFI -> stringResource(R.string.tun_interface_role_wifi)
                                    RuntimeConfigHelper.InterfaceRole.CELLULAR -> stringResource(R.string.tun_interface_role_cellular)
                                    RuntimeConfigHelper.InterfaceRole.ETHERNET -> stringResource(R.string.tun_interface_role_ethernet)
                                    RuntimeConfigHelper.InterfaceRole.OTHER -> null
                                }
                                ListItem(
                                    headlineContent = {
                                        Text(iface, style = MaterialTheme.typography.bodyLarge)
                                    },
                                    supportingContent = if (roleLabel != null) {
                                        {
                                            Text(
                                                roleLabel,
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    } else {
                                        null
                                    },
                                    trailingContent = {
                                        Checkbox(
                                            checked = checked,
                                            onCheckedChange = null,
                                        )
                                    },
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable {
                                            val updated = toggleCommaToken(activeInput, iface)
                                            if (selectedMode == RuntimeTunParams.IFACE_FILTER_EXCLUDE) {
                                                excludeInput = updated
                                            } else {
                                                includeInput = updated
                                            }
                                        },
                                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (selectedMode == localOnlyChoice) {
                            tunInterfaceFilterMode = RuntimeTunParams.IFACE_FILTER_INCLUDE
                            tunSharedInterfaces = ""
                            showInterfaceFilterDialog = false
                            ServiceTransitions.scope.launch {
                                Settings.tunInterfaceFilterMode = RuntimeTunParams.IFACE_FILTER_INCLUDE
                                Settings.tunSharedInterfaces = emptySet()
                                withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                            }
                            return@TextButton
                        }
                        val incSet = parseCommaOrLineTokens(includeInput).toSet()
                        val excSet = parseCommaOrLineTokens(excludeInput).toSet()
                        val invalidIfaces = (incSet + excSet).filterNot { RuntimeTunInjector.isValidInterfaceName(it) }
                        if (invalidIfaces.isNotEmpty()) {
                            Toast.makeText(context, R.string.tun_interface_name_invalid, Toast.LENGTH_SHORT).show()
                            return@TextButton
                        }
                        // Preserve empty IFACE_FILTER_INCLUDE (`include_interface: ["lo"]` local-only
                        // capture without hotspot/forwarded ingress); only collapse empty EXCLUDE.
                        val effectiveMode = when {
                            selectedMode == RuntimeTunParams.IFACE_FILTER_EXCLUDE && excSet.isEmpty() ->
                                RuntimeTunParams.IFACE_FILTER_ALL
                            else -> selectedMode
                        }
                        val sanitizedInc = incSet.filter { RuntimeTunInjector.isValidInterfaceName(it) }.toSet()
                        val sanitizedExc = excSet.filter { RuntimeTunInjector.isValidInterfaceName(it) }.toSet()
                        tunInterfaceFilterMode = effectiveMode
                        tunSharedInterfaces = sanitizedInc.sorted().joinToString(", ")
                        tunExcludeInterfaces = sanitizedExc.sorted().joinToString(", ")
                        showInterfaceFilterDialog = false
                        ServiceTransitions.scope.launch {
                            Settings.tunInterfaceFilterMode = effectiveMode
                            Settings.tunSharedInterfaces = sanitizedInc
                            Settings.tunExcludeInterfaces = sanitizedExc
                            withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                        }
                    },
                ) {
                    Text(stringResource(R.string.ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { showInterfaceFilterDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (showMacFilterDialog) {
        var selectedMode by remember(showMacFilterDialog, tunMacFilterMode) {
            mutableStateOf(tunMacFilterMode)
        }
        var includeInput by remember(showMacFilterDialog, tunIncludeMacs) {
            mutableStateOf(tunIncludeMacs)
        }
        var excludeInput by remember(showMacFilterDialog, tunExcludeMacs) {
            mutableStateOf(tunExcludeMacs)
        }
        val activeInput = if (selectedMode == RuntimeTunParams.MAC_FILTER_EXCLUDE) excludeInput else includeInput
        val activeNormalized = parseCommaOrLineTokens(activeInput)
            .mapNotNull(RuntimeTunInjector::normalizeMacAddress)
            .toSet()
        val modes = listOf(
            RuntimeTunParams.MAC_FILTER_ALL to stringResource(R.string.tun_mac_filter_all),
            RuntimeTunParams.MAC_FILTER_INCLUDE to stringResource(R.string.tun_mac_filter_include),
            RuntimeTunParams.MAC_FILTER_EXCLUDE to stringResource(R.string.tun_mac_filter_exclude),
        )
        AlertDialog(
            onDismissRequest = { showMacFilterDialog = false },
            title = { Text(stringResource(R.string.tun_mac_filter)) },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Column(modifier = Modifier.selectableGroup()) {
                        modes.forEach { (mode, label) ->
                            DialogRadioRow(
                                label = label,
                                selected = selectedMode == mode,
                                onClick = { selectedMode = mode },
                            )
                        }
                    }
                    if (selectedMode != RuntimeTunParams.MAC_FILTER_ALL) {
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedTextField(
                            value = activeInput,
                            onValueChange = { next ->
                                if (selectedMode == RuntimeTunParams.MAC_FILTER_EXCLUDE) {
                                    excludeInput = next
                                } else {
                                    includeInput = next
                                }
                            },
                            placeholder = { Text(stringResource(R.string.tun_mac_filter_hint)) },
                            singleLine = false,
                            maxLines = 3,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (detectedNeighbors.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = stringResource(R.string.tun_mac_detected),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            detectedNeighbors.forEach { neighbor ->
                                val checked = neighbor.mac in activeNormalized
                                ListItem(
                                    headlineContent = {
                                        Text(
                                            neighbor.mac,
                                            style = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
                                        )
                                    },
                                    supportingContent = {
                                        Text(
                                            "${neighbor.ip} · ${neighbor.iface}",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    },
                                    trailingContent = {
                                        Checkbox(checked = checked, onCheckedChange = null)
                                    },
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable {
                                            val updated = toggleCommaToken(activeInput, neighbor.mac)
                                            if (selectedMode == RuntimeTunParams.MAC_FILTER_EXCLUDE) {
                                                excludeInput = updated
                                            } else {
                                                includeInput = updated
                                            }
                                        },
                                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val incRaw = parseCommaOrLineTokens(includeInput)
                        val excRaw = parseCommaOrLineTokens(excludeInput)
                        val invalid = (incRaw + excRaw).firstOrNull { !RuntimeTunInjector.isValidMacAddress(it) }
                        if (invalid != null) {
                            Toast.makeText(
                                context,
                                context.getString(R.string.tun_mac_filter_invalid, invalid),
                                Toast.LENGTH_SHORT,
                            ).show()
                            return@TextButton
                        }
                        val sanitizedInc = incRaw.mapNotNull(RuntimeTunInjector::normalizeMacAddress).toSet()
                        val sanitizedExc = excRaw.mapNotNull(RuntimeTunInjector::normalizeMacAddress).toSet()
                        val effectiveMode = when {
                            selectedMode == RuntimeTunParams.MAC_FILTER_INCLUDE && sanitizedInc.isEmpty() ->
                                RuntimeTunParams.MAC_FILTER_ALL
                            selectedMode == RuntimeTunParams.MAC_FILTER_EXCLUDE && sanitizedExc.isEmpty() ->
                                RuntimeTunParams.MAC_FILTER_ALL
                            else -> selectedMode
                        }
                        tunMacFilterMode = effectiveMode
                        tunIncludeMacs = sanitizedInc.sorted().joinToString(", ")
                        tunExcludeMacs = sanitizedExc.sorted().joinToString(", ")
                        showMacFilterDialog = false
                        ServiceTransitions.scope.launch {
                            Settings.tunMacFilterMode = effectiveMode
                            Settings.tunIncludeMacAddresses = sanitizedInc
                            Settings.tunExcludeMacAddresses = sanitizedExc
                            withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                        }
                    },
                ) {
                    Text(stringResource(R.string.ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { showMacFilterDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (showBypassRuleSetsDialog) {
        RuleSetPickerDialog(
            title = stringResource(R.string.tun_bypass_rule_sets),
            placeholder = stringResource(R.string.tun_bypass_rule_sets_hint),
            initialValue = tunBypassRuleSets,
            detectedRuleSets = detectedRuleSets,
            onDismiss = { showBypassRuleSetsDialog = false },
            onConfirm = { set ->
                val conflict = set.intersect(parseCommaOrLineTokens(tunRouteRuleSets).toSet())
                if (conflict.isNotEmpty()) {
                    Toast.makeText(
                        context,
                        context.getString(R.string.tun_rule_set_overlap, conflict.sorted().joinToString(", ")),
                        Toast.LENGTH_LONG,
                    ).show()
                }
                tunBypassRuleSets = set.sorted().joinToString(", ")
                showBypassRuleSetsDialog = false
                ServiceTransitions.scope.launch {
                    Settings.tunBypassRuleSetTags = set
                    withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                }
            },
        )
    }

    if (showRouteRuleSetsDialog) {
        RuleSetPickerDialog(
            title = stringResource(R.string.tun_route_rule_sets),
            placeholder = stringResource(R.string.tun_route_rule_sets_hint),
            initialValue = tunRouteRuleSets,
            detectedRuleSets = detectedRuleSets,
            onDismiss = { showRouteRuleSetsDialog = false },
            onConfirm = { set ->
                val conflict = set.intersect(parseCommaOrLineTokens(tunBypassRuleSets).toSet())
                if (conflict.isNotEmpty()) {
                    Toast.makeText(
                        context,
                        context.getString(R.string.tun_rule_set_overlap, conflict.sorted().joinToString(", ")),
                        Toast.LENGTH_LONG,
                    ).show()
                }
                tunRouteRuleSets = set.sorted().joinToString(", ")
                showRouteRuleSetsDialog = false
                ServiceTransitions.scope.launch {
                    Settings.tunRouteRuleSetTags = set
                    withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                }
            },
        )
    }

    if (showEffectiveConfigDialog) {
        val preview = effectivePreview
        AlertDialog(
            onDismissRequest = { showEffectiveConfigDialog = false },
            title = { Text(stringResource(R.string.service_effective_config)) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 460.dp),
                ) {
                    if (effectiveConfigLoading) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.padding(vertical = 16.dp),
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                            Text(stringResource(R.string.service_effective_config_loading))
                        }
                    } else if (preview != null) {
                        if (preview.profileName.isNotBlank()) {
                            Text(
                                text = "${preview.profileName} (${preview.runMode})",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                        }
                        Text(
                            text = if (preview.error == null) {
                                stringResource(R.string.service_effective_config_valid)
                            } else {
                                stringResource(R.string.service_effective_config_invalid, preview.error)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (preview.error == null) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                        )
                        if (preview.compiledJson.isNotBlank()) {
                            val previewChunks = remember(preview.compiledJson) {
                                preview.compiledJson.lineSequence().chunked(40).map { it.joinToString("\n") }.toList()
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                            HorizontalDivider()
                            Spacer(modifier = Modifier.height(8.dp))
                            SelectionContainer(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f, fill = false),
                            ) {
                                LazyColumn(modifier = Modifier.fillMaxWidth()) {
                                    items(previewChunks.size) { index ->
                                        Text(
                                            text = previewChunks[index],
                                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val compiledJson = preview?.compiledJson.orEmpty()
                    if (!effectiveConfigLoading && compiledJson.isNotBlank()) {
                        TextButton(
                            onClick = {
                                val copied = runCatching {
                                    // Guard Android's ~1 MB Binder transaction limit on clipboard IPC.
                                    if (compiledJson.length > 262_144) {
                                        clipboardText = compiledJson.take(262_144)
                                    } else {
                                        clipboardText = compiledJson
                                    }
                                }.isSuccess
                                if (copied) {
                                    Toast.makeText(context, R.string.copied_to_clipboard, Toast.LENGTH_SHORT).show()
                                } else {
                                    Toast.makeText(context, R.string.error_title, Toast.LENGTH_SHORT).show()
                                }
                            },
                        ) {
                            Text(stringResource(R.string.per_app_proxy_action_copy))
                        }
                    }
                    TextButton(onClick = { showEffectiveConfigDialog = false }) {
                        Text(stringResource(R.string.ok))
                    }
                }
            },
        )
    }
}

@Composable
private fun RuleSetPickerDialog(
    title: String,
    placeholder: String,
    initialValue: String,
    detectedRuleSets: List<String>,
    onDismiss: () -> Unit,
    onConfirm: (Set<String>) -> Unit,
) {
    var input by remember(initialValue) { mutableStateOf(initialValue) }
    val activeTokens = parseCommaOrLineTokens(input)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    placeholder = { Text(placeholder) },
                    singleLine = false,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (detectedRuleSets.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = stringResource(R.string.tun_rule_sets_detected),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    detectedRuleSets.forEach { tag ->
                        val checked = tag in activeTokens
                        ListItem(
                            headlineContent = { Text(tag, style = MaterialTheme.typography.bodyLarge) },
                            trailingContent = { Checkbox(checked = checked, onCheckedChange = null) },
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    input = toggleCommaToken(input, tag)
                                },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(parseCommaOrLineTokens(input).toSet()) }) {
                Text(stringResource(R.string.ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

private fun parseCommaOrLineTokens(raw: String): List<String> = raw
    .split(",", "\n", "\r")
    .map { it.trim() }
    .filter { it.isNotEmpty() }
    .distinct()

private fun toggleCommaToken(raw: String, token: String): String {
    val tokens = parseCommaOrLineTokens(raw).toMutableList()
    if (token in tokens) {
        tokens.remove(token)
    } else {
        tokens.add(token)
    }
    return tokens.joinToString(", ")
}

private const val DISABLED_ALPHA = 0.38f

private fun cardRowShape(isFirst: Boolean, isLast: Boolean): Shape = when {
    isFirst && isLast -> RoundedCornerShape(12.dp)
    isFirst -> RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp)
    isLast -> RoundedCornerShape(bottomStart = 12.dp, bottomEnd = 12.dp)
    else -> RectangleShape
}

@Composable
private fun ServiceSectionHeader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = 32.dp, vertical = 8.dp),
    )
}

@Composable
private fun ServiceSwitchRow(
    title: String,
    subtitle: String,
    icon: ImageVector,
    checked: Boolean,
    enabled: Boolean = true,
    shape: Shape = RectangleShape,
    onCheckedChange: (Boolean) -> Unit,
) {
    val headlineColor = if (enabled) {
        Color.Unspecified
    } else {
        MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_ALPHA)
    }
    val supportingColor = if (enabled) {
        MaterialTheme.colorScheme.onSurfaceVariant
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = DISABLED_ALPHA)
    }
    val iconTint = if (enabled) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_ALPHA)
    }
    ListItem(
        headlineContent = {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = headlineColor,
            )
        },
        supportingContent = {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = supportingColor,
            )
        },
        leadingContent = {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
            )
        },
        trailingContent = {
            Switch(
                checked = checked,
                enabled = enabled,
                onCheckedChange = onCheckedChange,
            )
        },
        modifier = Modifier
            .clip(shape)
            .clickable(enabled = enabled) { onCheckedChange(!checked) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

@Composable
private fun ServiceOptionRow(
    title: String,
    subtitle: String,
    icon: ImageVector,
    trailingContent: (@Composable () -> Unit)? = null,
    enabled: Boolean = true,
    shape: Shape = RectangleShape,
    onClick: () -> Unit,
) {
    val headlineColor = if (enabled) {
        Color.Unspecified
    } else {
        MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_ALPHA)
    }
    val supportingColor = if (enabled) {
        MaterialTheme.colorScheme.onSurfaceVariant
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = DISABLED_ALPHA)
    }
    val iconTint = if (enabled) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_ALPHA)
    }
    ListItem(
        headlineContent = {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = headlineColor,
            )
        },
        supportingContent = {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = supportingColor,
            )
        },
        leadingContent = {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
            )
        },
        trailingContent = trailingContent,
        modifier = Modifier
            .clip(shape)
            .clickable(enabled = enabled, onClick = onClick),
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

@Composable
private fun DialogRadioRow(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .padding(horizontal = 4.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(
            selected = selected,
            onClick = null,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.padding(start = 12.dp),
        )
    }
}

@Composable
private fun ServiceRadioChoiceDialog(
    title: String,
    options: List<Pair<String, String>>,
    selectedValue: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(modifier = Modifier.selectableGroup()) {
                options.forEach { (value, label) ->
                    DialogRadioRow(
                        label = label,
                        selected = selectedValue == value,
                        onClick = { onSelect(value) },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

private const val ALLOW_BYPASS_DOC_URL =
    "https://developer.android.com/reference/android/net/VpnService.Builder#allowBypass()"
