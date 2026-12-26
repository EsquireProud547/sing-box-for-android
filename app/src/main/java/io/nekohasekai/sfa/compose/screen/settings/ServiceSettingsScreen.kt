package io.nekohasekai.sfa.compose.screen.settings

import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.PowerManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.ClickableText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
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
import io.nekohasekai.sfa.ktx.launchCustomTab
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServiceSettingsScreen(
    navController: NavController,
    serviceStatus: Status = Status.Stopped,
) {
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
        )
    }

    val context = LocalContext.current
    var isBatteryOptimizationIgnored by remember { mutableStateOf(false) }
    var allowBypass by remember { mutableStateOf(Settings.allowBypass) }
    var runMode by remember { mutableStateOf(Settings.runMode) }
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
    var tunStrictRoute by remember { mutableStateOf(Settings.tunStrictRoute) }
    var tunBypassPrivate by remember { mutableStateOf(Settings.tunBypassPrivateNetwork) }
    var tunAutoRedirect by remember { mutableStateOf(Settings.tunAutoRedirect) }
    var tunRootBypassDirect by remember { mutableStateOf(Settings.tunRootBypassDirect) }
    var tunMultiQueue by remember { mutableStateOf(Settings.tunMultiQueue) }
    var tunOverrideVpn by remember { mutableStateOf(Settings.tunOverrideAndroidVpn) }
    var tunSharedInterfaces by remember { mutableStateOf(Settings.tunSharedInterfaces.joinToString(", ")) }
    var tunBypassRuleSets by remember { mutableStateOf(Settings.tunBypassRuleSetTags.joinToString(", ")) }
    var rootBootScript by remember { mutableStateOf(Settings.rootBootScriptEnabled) }
    var isSyncingBootScript by remember { mutableStateOf(false) }

    var showStackDialog by remember { mutableStateOf(false) }
    var showMtuDialog by remember { mutableStateOf(false) }
    var showSharedIfacesDialog by remember { mutableStateOf(false) }
    var showBypassRuleSetsDialog by remember { mutableStateOf(false) }
    val isSwitchingMode by ServiceTransitions.isSwitchingMode.collectAsState()

    val notifyApplyChange = rememberApplyServiceChangeNotifier(serviceStatus)

    fun switchRunMode(targetMode: String) {
        if (runMode == targetMode || !ServiceTransitions.tryBeginModeSwitch()) return
        val appContext = context.applicationContext
        val wasRunning = serviceStatus == Status.Started || serviceStatus == Status.Starting
        // Run on the Application-lived ServiceTransitions.scope so navigating away from Settings
        // mid-switch cannot cancel the transition after stopping the old service.
        ServiceTransitions.scope.launch {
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
                    val message = e.message ?: appContext.getString(R.string.root_access_required)
                    withContext(Dispatchers.Main) {
                        Toast.makeText(appContext, message, Toast.LENGTH_LONG).show()
                    }
                    return@launch
                }
                // Synchronously stop the old mode (root daemon + iptables cleanup + libbox CommandServer)
                // and await its completion before starting the target mode.
                ServiceTransitions.prepareForSwitch(wasRunning)
                // When leaving ROOT_TUN, remove the Magisk boot script so the next reboot does not
                // force-launch RootTunService and overwrite the user's selected VPN mode.
                var bootScriptRemoved = true
                if (targetMode != ServiceMode.ROOT_TUN && Settings.rootBootScriptEnabled) {
                    val removeRes = RootDaemonController.syncBootScript(false)
                    if (removeRes.isSuccess) {
                        Settings.rootBootScriptEnabled = false
                    } else {
                        bootScriptRemoved = false
                        val errMsg = removeRes.exceptionOrNull()?.message ?: "Failed to remove boot script"
                        withContext(Dispatchers.Main) {
                            Toast.makeText(appContext, errMsg, Toast.LENGTH_LONG).show()
                        }
                    }
                }
                Settings.runMode = targetMode
                Settings.rebuildServiceMode()
                withContext(Dispatchers.Main) {
                    if (targetMode != ServiceMode.ROOT_TUN && bootScriptRemoved) {
                        rootBootScript = false
                    }
                    runMode = targetMode
                    if (wasRunning) {
                        if (targetMode == ServiceMode.VPN && VpnService.prepare(appContext) != null) {
                            // Route VPN permission consent through Activity-level GlobalEventBus so
                            // navigating away from Settings mid-switch never drops the consent prompt.
                            GlobalEventBus.tryEmit(UiEvent.RequestStartService)
                        } else {
                            BoxService.start()
                        }
                    }
                }
            } finally {
                ServiceTransitions.endModeSwitch()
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
        Spacer(modifier = Modifier.height(16.dp))

        Text(
            text = stringResource(R.string.run_mode),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 32.dp, vertical = 8.dp),
        )

        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        ) {
            Column {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.run_mode_vpn)) },
                    supportingContent = { Text(stringResource(R.string.run_mode_vpn_desc)) },
                    leadingContent = {
                        RadioButton(
                            selected = runMode == ServiceMode.VPN,
                            onClick = null,
                        )
                    },
                    modifier = Modifier.clickable(enabled = !isSwitchingMode) { switchRunMode(ServiceMode.VPN) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
                ListItem(
                    headlineContent = { Text(stringResource(R.string.run_mode_root_tun)) },
                    supportingContent = { Text(stringResource(R.string.run_mode_root_tun_desc)) },
                    leadingContent = {
                        RadioButton(
                            selected = runMode == ServiceMode.ROOT_TUN,
                            onClick = null,
                        )
                    },
                    modifier = Modifier.clickable(enabled = !isSwitchingMode) { switchRunMode(ServiceMode.ROOT_TUN) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
            }
        }

        // TUN & Network Section
        Spacer(modifier = Modifier.height(16.dp))

        Text(
            text = stringResource(R.string.tun_and_network),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 32.dp, vertical = 8.dp),
        )

        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        ) {
            Column {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.tun_stack)) },
                    supportingContent = {
                        Text(
                            when (tunStack) {
                                "go" -> stringResource(R.string.tun_stack_go)
                                "system" -> stringResource(R.string.tun_stack_system)
                                else -> stringResource(R.string.tun_stack_auto)
                            },
                        )
                    },
                    modifier = Modifier.clickable { showStackDialog = true },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
                ListItem(
                    headlineContent = { Text(stringResource(R.string.tun_mtu)) },
                    supportingContent = {
                        Text(if (tunMtu > 0) tunMtu.toString() else stringResource(R.string.tun_mtu_auto))
                    },
                    modifier = Modifier.clickable { showMtuDialog = true },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
                ListItem(
                    headlineContent = { Text(stringResource(R.string.tun_ipv6)) },
                    supportingContent = { Text(stringResource(R.string.tun_ipv6_desc)) },
                    trailingContent = {
                        Switch(
                            checked = tunIpv6,
                            onCheckedChange = { checked ->
                                tunIpv6 = checked
                                ServiceTransitions.scope.launch {
                                    Settings.tunIpv6Enabled = checked
                                    withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                                }
                            },
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
                ListItem(
                    headlineContent = { Text(stringResource(R.string.tun_strict_route)) },
                    supportingContent = { Text(stringResource(R.string.tun_strict_route_desc)) },
                    trailingContent = {
                        Switch(
                            checked = tunStrictRoute,
                            onCheckedChange = { checked ->
                                tunStrictRoute = checked
                                ServiceTransitions.scope.launch {
                                    Settings.tunStrictRoute = checked
                                    withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                                }
                            },
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
                ListItem(
                    headlineContent = { Text(stringResource(R.string.tun_bypass_private)) },
                    supportingContent = { Text(stringResource(R.string.tun_bypass_private_desc)) },
                    trailingContent = {
                        Switch(
                            checked = tunBypassPrivate,
                            onCheckedChange = { checked ->
                                tunBypassPrivate = checked
                                ServiceTransitions.scope.launch {
                                    Settings.tunBypassPrivateNetwork = checked
                                    withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                                }
                            },
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
                ListItem(
                    headlineContent = { Text(stringResource(R.string.network_tuning)) },
                    supportingContent = { Text(stringResource(R.string.network_tuning_desc)) },
                    trailingContent = {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                            contentDescription = null,
                        )
                    },
                    modifier = Modifier.clickable { navController.navigate("settings/network_tuning") },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
            }
        }

        if (runMode == ServiceMode.ROOT_TUN) {
            Spacer(modifier = Modifier.height(16.dp))

            Text(
                text = stringResource(R.string.root_tun_advanced),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 32.dp, vertical = 8.dp),
            )

            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            ) {
                Column {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.tun_auto_redirect)) },
                        supportingContent = { Text(stringResource(R.string.tun_auto_redirect_desc)) },
                        trailingContent = {
                            Switch(
                                checked = tunAutoRedirect,
                                onCheckedChange = { checked ->
                                    tunAutoRedirect = checked
                                    ServiceTransitions.scope.launch {
                                        Settings.tunAutoRedirect = checked
                                        withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                                    }
                                },
                            )
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    )
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.tun_root_bypass_direct)) },
                        supportingContent = { Text(stringResource(R.string.tun_root_bypass_direct_desc)) },
                        trailingContent = {
                            Switch(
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
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    )
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.tun_multi_queue)) },
                        supportingContent = { Text(stringResource(R.string.tun_multi_queue_desc)) },
                        trailingContent = {
                            Switch(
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
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    )
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.tun_override_android_vpn)) },
                        supportingContent = { Text(stringResource(R.string.tun_override_android_vpn_desc)) },
                        trailingContent = {
                            Switch(
                                checked = tunOverrideVpn,
                                onCheckedChange = { checked ->
                                    tunOverrideVpn = checked
                                    ServiceTransitions.scope.launch {
                                        Settings.tunOverrideAndroidVpn = checked
                                        withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                                    }
                                },
                            )
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    )
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.tun_shared_interfaces)) },
                        supportingContent = {
                            Text(tunSharedInterfaces.ifBlank { stringResource(R.string.tun_shared_interfaces_hint) })
                        },
                        modifier = Modifier.clickable { showSharedIfacesDialog = true },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    )
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.tun_bypass_rule_sets)) },
                        supportingContent = {
                            Text(tunBypassRuleSets.ifBlank { stringResource(R.string.tun_bypass_rule_sets_hint) })
                        },
                        modifier = Modifier.clickable { showBypassRuleSetsDialog = true },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    )
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.root_boot_script)) },
                        supportingContent = { Text(stringResource(R.string.root_boot_script_desc)) },
                        trailingContent = {
                            Switch(
                                checked = rootBootScript,
                                enabled = !isSyncingBootScript,
                                onCheckedChange = { checked ->
                                    if (isSyncingBootScript) return@Switch
                                    isSyncingBootScript = true
                                    val appContext = context.applicationContext
                                    // Run on ServiceTransitions.scope so backing out mid-su never leaves
                                    // the Magisk boot script out-of-sync with Settings.rootBootScriptEnabled.
                                    ServiceTransitions.scope.launch {
                                        try {
                                            val res = RootDaemonController.syncBootScript(checked)
                                            if (res.isSuccess) {
                                                Settings.rootBootScriptEnabled = checked
                                                withContext(Dispatchers.Main) {
                                                    rootBootScript = checked
                                                }
                                            } else {
                                                withContext(Dispatchers.Main) {
                                                    Toast.makeText(
                                                        appContext,
                                                        res.exceptionOrNull()?.message ?: "Failed",
                                                        Toast.LENGTH_LONG,
                                                    ).show()
                                                }
                                            }
                                        } finally {
                                            withContext(Dispatchers.Main) {
                                                isSyncingBootScript = false
                                            }
                                        }
                                    }
                                },
                            )
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    )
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
        AlertDialog(
            onDismissRequest = { showStackDialog = false },
            title = { Text(stringResource(R.string.tun_stack)) },
            text = {
                Column {
                    options.forEach { (value, label) ->
                        ListItem(
                            headlineContent = { Text(label) },
                            leadingContent = {
                                RadioButton(selected = tunStack == value, onClick = null)
                            },
                            modifier = Modifier.clickable {
                                tunStack = value
                                showStackDialog = false
                                ServiceTransitions.scope.launch {
                                    Settings.tunStack = value
                                    withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                                }
                            },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showStackDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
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
                Column {
                    presets.forEach { preset ->
                        val label = if (preset == 0) stringResource(R.string.tun_mtu_auto) else preset.toString()
                        ListItem(
                            headlineContent = { Text(label) },
                            leadingContent = {
                                RadioButton(selected = selectedPreset == preset, onClick = null)
                            },
                            modifier = Modifier.clickable {
                                selectedPreset = preset
                                if (preset > 0) {
                                    mtuInput = preset.toString()
                                }
                            },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        )
                    }
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.tun_mtu_custom)) },
                        leadingContent = {
                            RadioButton(selected = selectedPreset == -1, onClick = null)
                        },
                        modifier = Modifier.clickable { selectedPreset = -1 },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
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
                                Toast.makeText(context, "MTU must be between 1280 and 65535", Toast.LENGTH_SHORT).show()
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

    if (showSharedIfacesDialog) {
        var input by remember(showSharedIfacesDialog, tunSharedInterfaces) { mutableStateOf(tunSharedInterfaces) }
        AlertDialog(
            onDismissRequest = { showSharedIfacesDialog = false },
            title = { Text(stringResource(R.string.tun_shared_interfaces)) },
            text = {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    placeholder = { Text(stringResource(R.string.tun_shared_interfaces_hint)) },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val set = input.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                        tunSharedInterfaces = set.joinToString(", ")
                        showSharedIfacesDialog = false
                        ServiceTransitions.scope.launch {
                            Settings.tunSharedInterfaces = set
                            withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                        }
                    },
                ) {
                    Text(stringResource(R.string.ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { showSharedIfacesDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (showBypassRuleSetsDialog) {
        var input by remember(showBypassRuleSetsDialog, tunBypassRuleSets) { mutableStateOf(tunBypassRuleSets) }
        AlertDialog(
            onDismissRequest = { showBypassRuleSetsDialog = false },
            title = { Text(stringResource(R.string.tun_bypass_rule_sets)) },
            text = {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    placeholder = { Text(stringResource(R.string.tun_bypass_rule_sets_hint)) },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val set = input.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                        tunBypassRuleSets = set.joinToString(", ")
                        showBypassRuleSetsDialog = false
                        ServiceTransitions.scope.launch {
                            Settings.tunBypassRuleSetTags = set
                            withContext(Dispatchers.Main) { notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload) }
                        }
                    },
                ) {
                    Text(stringResource(R.string.ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { showBypassRuleSetsDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

private const val ALLOW_BYPASS_DOC_URL =
    "https://developer.android.com/reference/android/net/VpnService.Builder#allowBypass()"
