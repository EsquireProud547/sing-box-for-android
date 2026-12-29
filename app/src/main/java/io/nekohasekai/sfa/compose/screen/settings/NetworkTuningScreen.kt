package io.nekohasekai.sfa.compose.screen.settings

import android.os.Build
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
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
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.override.RuntimeTunInjector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private val networkTuningSaveMutex = Mutex()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NetworkTuningScreen(
    navController: NavController,
    serviceStatus: Status = Status.Stopped,
) {
    val context = LocalContext.current
    val notifyApplyChange = rememberApplyServiceChangeNotifier(serviceStatus)
    val isRootTun = Settings.runMode == ServiceMode.ROOT_TUN
    val isNormal = Settings.runMode == ServiceMode.NORMAL

    var dnsOptimistic by remember { mutableStateOf(Settings.dnsOptimisticEnabled) }
    var dnsOptimisticTimeout by remember { mutableStateOf(Settings.dnsOptimisticTimeout) }
    var cacheStoreDns by remember { mutableStateOf(Settings.cacheStoreDns) }
    var cacheStoreFakeIp by remember { mutableStateOf(Settings.cacheStoreFakeIp) }
    var dnsReverseMapping by remember { mutableStateOf(Settings.dnsReverseMapping) }
    var dnsClientSubnet by remember { mutableStateOf(Settings.dnsClientSubnet) }
    var dnsDisableCache by remember { mutableStateOf(Settings.dnsDisableCache) }
    var dnsStrategy by remember { mutableStateOf(Settings.dnsStrategy) }
    var dnsTimeout by remember { mutableStateOf(Settings.dnsTimeout) }
    var dnsCacheCapacity by remember { mutableIntStateOf(Settings.dnsCacheCapacity) }

    var showClientSubnetDialog by remember { mutableStateOf(false) }

    var udpMapping by remember { mutableStateOf(Settings.tunUdpMapping) }
    var udpFiltering by remember { mutableStateOf(Settings.tunUdpFiltering) }
    var udpTimeout by remember { mutableStateOf(Settings.tunUdpTimeout) }
    var udpNatMax by remember { mutableIntStateOf(Settings.tunUdpNatMax) }
    var networkStrategy by remember { mutableStateOf(Settings.routeNetworkStrategy) }
    var fallbackDelay by remember { mutableStateOf(Settings.routeFallbackDelay) }
    var appendHttpProxy by remember { mutableStateOf(Settings.tunAppendHttpProxy) }

    var advancedExpanded by remember { mutableStateOf(false) }
    var tcpFastOpen by remember { mutableStateOf(Settings.dialerTcpFastOpen) }
    var tcpMultiPath by remember { mutableStateOf(Settings.dialerTcpMultiPath) }
    var udpFragment by remember { mutableStateOf(Settings.dialerUdpFragment) }
    var connectTimeout by remember { mutableStateOf(Settings.dialerConnectTimeout) }
    var tcpKeepAliveMode by remember { mutableStateOf(Settings.dialerTcpKeepAliveMode) }
    var findProcess by remember { mutableStateOf(Settings.routeFindProcess) }
    var sniffMode by remember { mutableStateOf(Settings.routeSniffMode) }
    var sniffTimeout by remember { mutableStateOf(Settings.routeSniffTimeout) }

    var showResetDialog by remember { mutableStateOf(false) }
    var activeOptionDialog by remember { mutableStateOf<OptionDialogSpec?>(null) }

    fun saveAndReload(block: () -> Unit) {
        ServiceTransitions.scope.launch {
            networkTuningSaveMutex.withLock {
                block()
            }
            withContext(Dispatchers.Main) {
                notifyApplyChange(UiEvent.ApplyServiceChange.Mode.Reload)
            }
        }
    }

    OverrideTopBar {
        TopAppBar(
            title = { Text(stringResource(R.string.network_tuning)) },
            navigationIcon = {
                IconButton(onClick = { navController.navigateUp() }) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.content_description_back),
                    )
                }
            },
            actions = {
                IconButton(onClick = { showResetDialog = true }) {
                    Icon(
                        imageVector = Icons.Outlined.RestartAlt,
                        contentDescription = stringResource(R.string.tuning_reset),
                    )
                }
            },
        )
    }

    val followLabel = stringResource(R.string.tuning_follow_profile)
    val enabledLabel = stringResource(R.string.tuning_enabled)
    val disabledLabel = stringResource(R.string.tuning_disabled)

    val strategyOptions = listOf(
        "" to followLabel,
        "prefer_ipv4" to stringResource(R.string.tuning_strategy_prefer_ipv4),
        "prefer_ipv6" to stringResource(R.string.tuning_strategy_prefer_ipv6),
        "ipv4_only" to stringResource(R.string.tuning_strategy_ipv4_only),
        "ipv6_only" to stringResource(R.string.tuning_strategy_ipv6_only),
    )
    val natBehaviorOptions = listOf(
        "" to followLabel,
        "endpoint_independent" to stringResource(R.string.tuning_nat_endpoint_independent),
        "address_dependent" to stringResource(R.string.tuning_nat_address_dependent),
        "address_and_port_dependent" to stringResource(R.string.tuning_nat_address_port_dependent),
    )
    val netStrategyOptions = listOf(
        "" to followLabel,
        "fallback" to stringResource(R.string.tuning_net_fallback),
        "hybrid" to stringResource(R.string.tuning_net_hybrid),
    )
    val keepAliveOptions = listOf(
        "" to followLabel,
        "disabled" to disabledLabel,
        "power_save" to stringResource(R.string.tuning_ka_power_save),
        "keep_fresh" to stringResource(R.string.tuning_ka_keep_fresh),
    )
    val triStateOptions = listOf(
        "" to followLabel,
        "enabled" to enabledLabel,
        "disabled" to disabledLabel,
    )

    val scaffoldPadding = LocalScaffoldPadding.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .verticalScroll(rememberScrollState())
            .padding(
                top = scaffoldPadding.calculateTopPadding() + 8.dp,
                bottom = scaffoldPadding.calculateBottomPadding() + 16.dp,
            ),
    ) {
        // Section 1: DNS
        SectionHeader(stringResource(R.string.tuning_section_dns))
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        ) {
            Column {
                SwitchRow(
                    title = stringResource(R.string.tuning_dns_optimistic),
                    subtitle = stringResource(R.string.tuning_dns_optimistic_desc),
                    checked = dnsOptimistic && !dnsDisableCache,
                    shape = tuningCardRowShape(isFirst = true, isLast = false),
                    onCheckedChange = { checked ->
                        dnsOptimistic = checked
                        if (checked) {
                            dnsDisableCache = false
                        }
                        saveAndReload {
                            Settings.dnsOptimisticEnabled = checked
                            if (checked) {
                                Settings.dnsDisableCache = false
                            }
                        }
                    },
                )
                AnimatedVisibility(visible = dnsOptimistic && !dnsDisableCache) {
                    val opts = listOf("1d" to "1d", "3d" to "3d", "7d" to "7d")
                    val title = stringResource(R.string.tuning_dns_optimistic_timeout)
                    OptionRow(
                        title = title,
                        valueLabel = dnsOptimisticTimeout.ifBlank { "3d" },
                        onClick = {
                            activeOptionDialog = OptionDialogSpec(title, opts, dnsOptimisticTimeout) { v ->
                                dnsOptimisticTimeout = v
                                saveAndReload { Settings.dnsOptimisticTimeout = v }
                            }
                        },
                    )
                }
                SwitchRow(
                    title = stringResource(R.string.tuning_dns_disable_cache),
                    subtitle = stringResource(R.string.tuning_dns_disable_cache_desc),
                    checked = dnsDisableCache,
                    onCheckedChange = { checked ->
                        dnsDisableCache = checked
                        if (checked) {
                            dnsOptimistic = false
                        }
                        saveAndReload {
                            Settings.dnsDisableCache = checked
                            if (checked) {
                                Settings.dnsOptimisticEnabled = false
                            }
                        }
                    },
                )
                SwitchRow(
                    title = stringResource(R.string.tuning_cache_store_dns),
                    subtitle = stringResource(R.string.tuning_cache_store_dns_desc),
                    checked = cacheStoreDns,
                    onCheckedChange = { checked ->
                        cacheStoreDns = checked
                        saveAndReload { Settings.cacheStoreDns = checked }
                    },
                )
                SwitchRow(
                    title = stringResource(R.string.tuning_cache_store_fakeip),
                    subtitle = stringResource(R.string.tuning_cache_store_fakeip_desc),
                    checked = cacheStoreFakeIp,
                    onCheckedChange = { checked ->
                        cacheStoreFakeIp = checked
                        saveAndReload { Settings.cacheStoreFakeIp = checked }
                    },
                )
                SwitchRow(
                    title = stringResource(R.string.tuning_dns_reverse_mapping),
                    subtitle = stringResource(R.string.tuning_dns_reverse_mapping_desc),
                    checked = dnsReverseMapping,
                    onCheckedChange = { checked ->
                        dnsReverseMapping = checked
                        saveAndReload { Settings.dnsReverseMapping = checked }
                    },
                )
                OptionRow(
                    title = stringResource(R.string.tuning_dns_client_subnet),
                    valueLabel = dnsClientSubnet.ifBlank { followLabel },
                    onClick = { showClientSubnetDialog = true },
                )
                val strategyTitle = stringResource(R.string.tuning_dns_strategy)
                OptionRow(
                    title = strategyTitle,
                    valueLabel = labelFor(strategyOptions, dnsStrategy, followLabel),
                    onClick = {
                        activeOptionDialog = OptionDialogSpec(strategyTitle, strategyOptions, dnsStrategy) { v ->
                            dnsStrategy = v
                            saveAndReload { Settings.dnsStrategy = v }
                        }
                    },
                )
                val dnsTimeoutTitle = stringResource(R.string.tuning_dns_timeout)
                val dnsTimeoutOpts = listOf("" to followLabel, "3s" to "3s", "5s" to "5s", "10s" to "10s", "15s" to "15s")
                OptionRow(
                    title = dnsTimeoutTitle,
                    valueLabel = labelFor(dnsTimeoutOpts, dnsTimeout, followLabel),
                    onClick = {
                        activeOptionDialog = OptionDialogSpec(dnsTimeoutTitle, dnsTimeoutOpts, dnsTimeout) { v ->
                            dnsTimeout = v
                            saveAndReload { Settings.dnsTimeout = v }
                        }
                    },
                )
                val capTitle = stringResource(R.string.tuning_dns_cache_capacity)
                val capOpts = listOf("0" to followLabel, "2048" to "2048", "4096" to "4096", "8192" to "8192", "16384" to "16384")
                OptionRow(
                    title = capTitle,
                    valueLabel = labelFor(capOpts, dnsCacheCapacity.toString(), followLabel),
                    shape = tuningCardRowShape(isFirst = false, isLast = true),
                    onClick = {
                        activeOptionDialog = OptionDialogSpec(capTitle, capOpts, dnsCacheCapacity.toString()) { v ->
                            val parsed = v.toIntOrNull() ?: 0
                            dnsCacheCapacity = parsed
                            saveAndReload { Settings.dnsCacheCapacity = parsed }
                        }
                    },
                )
            }
        }

        // Section 2: Connection & NAT
        Spacer(modifier = Modifier.height(16.dp))
        SectionHeader(stringResource(R.string.tuning_section_nat))
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        ) {
            Column {
                val showFallbackDelay = !isRootTun && networkStrategy == "fallback"
                val showAppendHttpProxy = !isRootTun && !isNormal && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                if (!isNormal) {
                    val mappingTitle = stringResource(R.string.tuning_udp_mapping)
                    OptionRow(
                        title = mappingTitle,
                        valueLabel = labelFor(natBehaviorOptions, udpMapping, followLabel),
                        shape = tuningCardRowShape(isFirst = true, isLast = false),
                        onClick = {
                            activeOptionDialog = OptionDialogSpec(mappingTitle, natBehaviorOptions, udpMapping) { v ->
                                udpMapping = v
                                saveAndReload { Settings.tunUdpMapping = v }
                            }
                        },
                    )
                    val filteringTitle = stringResource(R.string.tuning_udp_filtering)
                    OptionRow(
                        title = filteringTitle,
                        valueLabel = labelFor(natBehaviorOptions, udpFiltering, followLabel),
                        onClick = {
                            activeOptionDialog = OptionDialogSpec(filteringTitle, natBehaviorOptions, udpFiltering) { v ->
                                udpFiltering = v
                                saveAndReload { Settings.tunUdpFiltering = v }
                            }
                        },
                    )
                    val udpTimeoutTitle = stringResource(R.string.tuning_udp_timeout)
                    val udpTimeoutOpts = listOf("" to followLabel, "1m" to "1m", "3m" to "3m", "5m" to "5m", "10m" to "10m")
                    OptionRow(
                        title = udpTimeoutTitle,
                        valueLabel = labelFor(udpTimeoutOpts, udpTimeout, followLabel),
                        onClick = {
                            activeOptionDialog = OptionDialogSpec(udpTimeoutTitle, udpTimeoutOpts, udpTimeout) { v ->
                                udpTimeout = v
                                saveAndReload { Settings.tunUdpTimeout = v }
                            }
                        },
                    )
                    val natMaxTitle = stringResource(R.string.tuning_udp_nat_max)
                    val natMaxAuto = stringResource(R.string.tuning_udp_nat_max_auto)
                    val natMaxOpts = listOf("0" to natMaxAuto, "2048" to "2048", "4096" to "4096", "8192" to "8192", "16384" to "16384")
                    OptionRow(
                        title = natMaxTitle,
                        valueLabel = labelFor(natMaxOpts, udpNatMax.toString(), natMaxAuto),
                        shape = tuningCardRowShape(isFirst = false, isLast = isRootTun),
                        onClick = {
                            activeOptionDialog = OptionDialogSpec(natMaxTitle, natMaxOpts, udpNatMax.toString()) { v ->
                                val parsed = v.toIntOrNull() ?: 0
                                udpNatMax = parsed
                                saveAndReload { Settings.tunUdpNatMax = parsed }
                            }
                        },
                    )
                }
                if (!isRootTun) {
                    val netStrategyTitle = stringResource(R.string.tuning_network_strategy)
                    OptionRow(
                        title = netStrategyTitle,
                        valueLabel = labelFor(netStrategyOptions, networkStrategy, followLabel),
                        shape = tuningCardRowShape(
                            isFirst = isNormal,
                            isLast = !showFallbackDelay && !showAppendHttpProxy,
                        ),
                        onClick = {
                            activeOptionDialog = OptionDialogSpec(netStrategyTitle, netStrategyOptions, networkStrategy) { v ->
                                networkStrategy = v
                                saveAndReload { Settings.routeNetworkStrategy = v }
                            }
                        },
                    )
                    AnimatedVisibility(visible = showFallbackDelay) {
                        val fbTitle = stringResource(R.string.tuning_fallback_delay)
                        val fbOpts = listOf("" to followLabel, "150ms" to "150ms", "300ms" to "300ms", "500ms" to "500ms", "1s" to "1s")
                        OptionRow(
                            title = fbTitle,
                            valueLabel = labelFor(fbOpts, fallbackDelay, followLabel),
                            shape = tuningCardRowShape(isFirst = false, isLast = !showAppendHttpProxy),
                            onClick = {
                                activeOptionDialog = OptionDialogSpec(fbTitle, fbOpts, fallbackDelay) { v ->
                                    fallbackDelay = v
                                    saveAndReload { Settings.routeFallbackDelay = v }
                                }
                            },
                        )
                    }
                    if (showAppendHttpProxy) {
                        SwitchRow(
                            title = stringResource(R.string.tuning_append_http_proxy),
                            subtitle = stringResource(R.string.tuning_append_http_proxy_desc),
                            checked = appendHttpProxy,
                            shape = tuningCardRowShape(isFirst = false, isLast = true),
                            onCheckedChange = { checked ->
                                appendHttpProxy = checked
                                saveAndReload {
                                    Settings.tunAppendHttpProxy = checked
                                    if (checked) {
                                        Settings.systemProxyEnabled = true
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }

        // Section 3: Advanced Dialer & Routing (Collapsible)
        val advancedModifiedCount = remember(
            tcpFastOpen,
            tcpMultiPath,
            udpFragment,
            connectTimeout,
            tcpKeepAliveMode,
            findProcess,
            sniffMode,
            sniffTimeout,
        ) {
            var count = 0
            if (tcpFastOpen) count++
            if (tcpMultiPath) count++
            if (udpFragment) count++
            if (connectTimeout.isNotEmpty()) count++
            if (tcpKeepAliveMode.isNotEmpty()) count++
            if (findProcess.isNotEmpty()) count++
            if (sniffMode.isNotEmpty()) count++
            if (sniffMode != "disabled" && sniffTimeout.isNotEmpty()) count++
            count
        }
        Spacer(modifier = Modifier.height(16.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { advancedExpanded = !advancedExpanded }
                .padding(horizontal = 32.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.tuning_section_advanced),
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
                imageVector = if (advancedExpanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
        }
        AnimatedVisibility(visible = advancedExpanded) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            ) {
                Column {
                    val showSniffTimeout = sniffMode != "disabled"
                    SwitchRow(
                        title = stringResource(R.string.tuning_tcp_fast_open),
                        subtitle = stringResource(R.string.tuning_tcp_fast_open_desc),
                        checked = tcpFastOpen,
                        shape = tuningCardRowShape(isFirst = true, isLast = false),
                        onCheckedChange = { checked ->
                            tcpFastOpen = checked
                            saveAndReload { Settings.dialerTcpFastOpen = checked }
                        },
                    )
                    SwitchRow(
                        title = stringResource(R.string.tuning_tcp_multi_path),
                        subtitle = stringResource(R.string.tuning_tcp_multi_path_desc),
                        checked = tcpMultiPath,
                        onCheckedChange = { checked ->
                            tcpMultiPath = checked
                            saveAndReload { Settings.dialerTcpMultiPath = checked }
                        },
                    )
                    SwitchRow(
                        title = stringResource(R.string.tuning_udp_fragment),
                        subtitle = stringResource(R.string.tuning_udp_fragment_desc),
                        checked = udpFragment,
                        onCheckedChange = { checked ->
                            udpFragment = checked
                            saveAndReload { Settings.dialerUdpFragment = checked }
                        },
                    )
                    val connTitle = stringResource(R.string.tuning_connect_timeout)
                    val connOpts = listOf("" to followLabel, "3s" to "3s", "5s" to "5s", "10s" to "10s", "15s" to "15s")
                    OptionRow(
                        title = connTitle,
                        valueLabel = labelFor(connOpts, connectTimeout, followLabel),
                        onClick = {
                            activeOptionDialog = OptionDialogSpec(connTitle, connOpts, connectTimeout) { v ->
                                connectTimeout = v
                                saveAndReload { Settings.dialerConnectTimeout = v }
                            }
                        },
                    )
                    val kaTitle = stringResource(R.string.tuning_tcp_keep_alive)
                    OptionRow(
                        title = kaTitle,
                        valueLabel = labelFor(keepAliveOptions, tcpKeepAliveMode, followLabel),
                        onClick = {
                            activeOptionDialog = OptionDialogSpec(kaTitle, keepAliveOptions, tcpKeepAliveMode) { v ->
                                tcpKeepAliveMode = v
                                saveAndReload { Settings.dialerTcpKeepAliveMode = v }
                            }
                        },
                    )
                    val procTitle = stringResource(R.string.tuning_find_process)
                    OptionRow(
                        title = procTitle,
                        subtitle = stringResource(R.string.tuning_find_process_desc),
                        valueLabel = labelFor(triStateOptions, findProcess, followLabel),
                        onClick = {
                            activeOptionDialog = OptionDialogSpec(procTitle, triStateOptions, findProcess) { v ->
                                findProcess = v
                                saveAndReload { Settings.routeFindProcess = v }
                            }
                        },
                    )
                    val sniffTitle = stringResource(R.string.tuning_sniff)
                    OptionRow(
                        title = sniffTitle,
                        valueLabel = labelFor(triStateOptions, sniffMode, followLabel),
                        shape = tuningCardRowShape(isFirst = false, isLast = !showSniffTimeout),
                        onClick = {
                            activeOptionDialog = OptionDialogSpec(sniffTitle, triStateOptions, sniffMode) { v ->
                                sniffMode = v
                                saveAndReload { Settings.routeSniffMode = v }
                            }
                        },
                    )
                    AnimatedVisibility(visible = showSniffTimeout) {
                        val stTitle = stringResource(R.string.tuning_sniff_timeout)
                        val stOpts = listOf("" to followLabel, "100ms" to "100ms", "200ms" to "200ms", "300ms" to "300ms", "500ms" to "500ms")
                        OptionRow(
                            title = stTitle,
                            valueLabel = labelFor(stOpts, sniffTimeout, followLabel),
                            shape = tuningCardRowShape(isFirst = false, isLast = true),
                            onClick = {
                                activeOptionDialog = OptionDialogSpec(stTitle, stOpts, sniffTimeout) { v ->
                                    sniffTimeout = v
                                    saveAndReload { Settings.routeSniffTimeout = v }
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    activeOptionDialog?.let { spec ->
        AlertDialog(
            onDismissRequest = { activeOptionDialog = null },
            title = { Text(spec.title) },
            text = {
                Column(modifier = Modifier.selectableGroup()) {
                    spec.options.forEach { (value, label) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .selectable(
                                    selected = spec.selected == value,
                                    role = Role.RadioButton,
                                    onClick = {
                                        spec.onSelect(value)
                                        activeOptionDialog = null
                                    },
                                )
                                .padding(horizontal = 4.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = spec.selected == value, onClick = null)
                            Text(
                                text = label,
                                style = MaterialTheme.typography.bodyLarge,
                                modifier = Modifier.padding(start = 12.dp),
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { activeOptionDialog = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (showClientSubnetDialog) {
        var input by remember(showClientSubnetDialog, dnsClientSubnet) { mutableStateOf(dnsClientSubnet) }
        AlertDialog(
            onDismissRequest = { showClientSubnetDialog = false },
            title = { Text(stringResource(R.string.tuning_dns_client_subnet)) },
            text = {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    placeholder = { Text(stringResource(R.string.tuning_dns_client_subnet_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val trimmed = input.trim()
                        if (trimmed.isNotEmpty() && !RuntimeTunInjector.isValidClientSubnet(trimmed)) {
                            Toast.makeText(
                                context,
                                context.getString(R.string.tuning_dns_client_subnet_invalid, trimmed),
                                Toast.LENGTH_SHORT,
                            ).show()
                            return@TextButton
                        }
                        dnsClientSubnet = trimmed
                        showClientSubnetDialog = false
                        saveAndReload { Settings.dnsClientSubnet = trimmed }
                    },
                ) {
                    Text(stringResource(R.string.ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { showClientSubnetDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (showResetDialog) {
        AlertDialog(
            onDismissRequest = { showResetDialog = false },
            title = { Text(stringResource(R.string.tuning_reset)) },
            text = { Text(stringResource(R.string.tuning_reset_confirm)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showResetDialog = false
                        dnsOptimistic = false
                        dnsOptimisticTimeout = "3d"
                        cacheStoreDns = false
                        cacheStoreFakeIp = false
                        dnsReverseMapping = false
                        dnsClientSubnet = ""
                        dnsDisableCache = false
                        dnsStrategy = ""
                        dnsTimeout = ""
                        dnsCacheCapacity = 0
                        udpMapping = ""
                        udpFiltering = ""
                        udpTimeout = ""
                        udpNatMax = 0
                        networkStrategy = ""
                        fallbackDelay = ""
                        appendHttpProxy = false
                        tcpFastOpen = false
                        tcpMultiPath = false
                        udpFragment = false
                        connectTimeout = ""
                        tcpKeepAliveMode = ""
                        findProcess = ""
                        sniffMode = ""
                        sniffTimeout = ""
                        saveAndReload { Settings.resetNetworkTuning() }
                    },
                ) {
                    Text(stringResource(R.string.ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

private data class OptionDialogSpec(
    val title: String,
    val options: List<Pair<String, String>>,
    val selected: String,
    val onSelect: (String) -> Unit,
)

private fun labelFor(options: List<Pair<String, String>>, value: String, fallback: String): String = options.firstOrNull { it.first == value }?.second ?: fallback

@Composable
private fun SectionHeader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = 32.dp, vertical = 8.dp),
    )
}

private fun tuningCardRowShape(isFirst: Boolean, isLast: Boolean): Shape = when {
    isFirst && isLast -> RoundedCornerShape(12.dp)
    isFirst -> RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp)
    isLast -> RoundedCornerShape(bottomStart = 12.dp, bottomEnd = 12.dp)
    else -> RectangleShape
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    shape: Shape = RectangleShape,
    onCheckedChange: (Boolean) -> Unit,
) {
    ListItem(
        headlineContent = {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
            )
        },
        supportingContent = if (subtitle != null) {
            {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            null
        },
        trailingContent = {
            Switch(checked = checked, onCheckedChange = onCheckedChange)
        },
        modifier = Modifier
            .clip(shape)
            .clickable { onCheckedChange(!checked) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

@Composable
private fun OptionRow(
    title: String,
    valueLabel: String,
    subtitle: String? = null,
    shape: Shape = RectangleShape,
    onClick: () -> Unit,
) {
    ListItem(
        headlineContent = {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
            )
        },
        supportingContent = {
            Text(
                text = if (subtitle != null) "$valueLabel · $subtitle" else valueLabel,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        modifier = Modifier
            .clip(shape)
            .clickable(onClick = onClick),
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}
