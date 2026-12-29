package io.nekohasekai.sfa.compose.screen.tools

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.AdminPanelSettings
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Route
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import io.nekohasekai.sfa.R
import io.nekohasekai.sfa.bg.PreflightCheckId
import io.nekohasekai.sfa.bg.PreflightResult
import io.nekohasekai.sfa.bg.PreflightStatus
import io.nekohasekai.sfa.compose.topbar.LocalScaffoldPadding
import io.nekohasekai.sfa.compose.topbar.OverrideTopBar
import io.nekohasekai.sfa.constant.ServiceMode
import io.nekohasekai.sfa.ktx.clipboardText
import io.nekohasekai.sfa.utils.ExitInfoClient
import io.nekohasekai.sfa.utils.ProbeRoutingKind

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun DiagnosticsScreen(
    navController: NavController,
    viewModel: DiagnosticsViewModel = viewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    val context = LocalContext.current

    LaunchedEffect(Unit) {
        viewModel.refreshRoutingStatus()
    }

    OverrideTopBar {
        TopAppBar(
            title = { Text(stringResource(R.string.title_diagnostics)) },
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

    val scaffoldPadding = LocalScaffoldPadding.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .verticalScroll(rememberScrollState())
            .padding(scaffoldPadding)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 0. Active diagnostic routing context banner
        val routePathSummary = when (state.routingKind) {
            ProbeRoutingKind.DIRECT_STOPPED -> stringResource(R.string.diagnostics_route_stopped)
            ProbeRoutingKind.VPN_TUN -> stringResource(R.string.diagnostics_route_vpn_tun)
            ProbeRoutingKind.LOCAL_PROXY -> if (state.activeServiceMode == ServiceMode.ROOT_TUN) {
                stringResource(R.string.diagnostics_route_root_proxy, state.proxyEndpointLabel)
            } else {
                stringResource(R.string.diagnostics_route_normal_proxy, state.proxyEndpointLabel)
            }
            ProbeRoutingKind.MISSING_LOCAL_PROXY -> if (state.activeServiceMode == ServiceMode.ROOT_TUN) {
                stringResource(R.string.diagnostics_missing_root_local_proxy)
            } else {
                stringResource(R.string.diagnostics_missing_normal_local_proxy)
            }
        }
        val isMissingProxy = state.routingKind == ProbeRoutingKind.MISSING_LOCAL_PROXY
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = if (isMissingProxy) {
                MaterialTheme.colorScheme.errorContainer
            } else {
                MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f)
            },
            shape = RoundedCornerShape(12.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Outlined.Route,
                    contentDescription = null,
                    tint = if (isMissingProxy) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.onSecondaryContainer
                    },
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = routePathSummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isMissingProxy) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.onSecondaryContainer
                    },
                )
            }
        }

        // 1. Exit IP & ASN card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Outlined.Public,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.diagnostics_exit_asn_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = viewModel::toggleHideExitIp,
                            modifier = Modifier.size(32.dp),
                        ) {
                            Icon(
                                imageVector = if (state.hideExitIp) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                contentDescription = stringResource(R.string.dashboard_exit_ip_toggle_mask),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        IconButton(
                            onClick = viewModel::refreshExitInfo,
                            enabled = !state.exitLoading,
                            modifier = Modifier.size(32.dp),
                        ) {
                            if (state.exitLoading) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(
                                    imageVector = Icons.Outlined.Refresh,
                                    contentDescription = stringResource(R.string.dashboard_exit_ip_refresh),
                                    modifier = Modifier.size(18.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                val info = state.exitInfo
                when {
                    info != null -> {
                        val shownIp = if (state.hideExitIp) ExitInfoClient.maskIpAddress(info.ip) else info.ip
                        Text(
                            text = shownIp,
                            style = MaterialTheme.typography.bodyLarge.copy(
                                fontFamily = FontFamily.Monospace,
                                fontFeatureSettings = "tnum",
                            ),
                            fontWeight = FontWeight.Medium,
                        )
                        val detail = listOf(info.countryCode, info.country, info.asnOperatorSummary)
                            .filter { it.isNotBlank() }
                            .joinToString(" · ")
                        if (detail.isNotBlank()) {
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = detail,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    state.exitError != null -> {
                        Text(
                            text = state.exitError!!,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }

                    else -> {
                        Text(
                            text = stringResource(R.string.dashboard_exit_ip_tap_refresh),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.clickable(onClick = viewModel::refreshExitInfo),
                        )
                    }
                }
            }
        }

        // 2. DNS Lookup & FakeIP detection card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Outlined.Dns,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.diagnostics_dns_lookup_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = state.dnsQuery,
                        onValueChange = viewModel::updateDnsQuery,
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        label = { Text(stringResource(R.string.diagnostics_dns_domain_label)) },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { viewModel.runDnsLookup() }),
                    )
                    Button(
                        onClick = { viewModel.runDnsLookup() },
                        enabled = !state.dnsLoading && state.dnsQuery.isNotBlank(),
                    ) {
                        if (state.dnsLoading) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        } else {
                            Text(stringResource(R.string.diagnostics_action_query))
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("www.google.com", "www.baidu.com", "github.com").forEach { preset ->
                        AssistChip(
                            onClick = { viewModel.runDnsLookup(preset) },
                            label = { Text(preset, style = MaterialTheme.typography.labelSmall) },
                        )
                    }
                }
                state.dnsResult?.let { res ->
                    Spacer(modifier = Modifier.height(8.dp))
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.diagnostics_dns_elapsed, res.host, res.elapsedMs),
                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (res.bypassedCore) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.diagnostics_dns_bypass_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    if (res.error != null) {
                        Text(
                            text = res.error,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    } else if (res.entries.isEmpty()) {
                        Text(
                            text = stringResource(R.string.diagnostics_dns_empty),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        res.entries.forEach { entry ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = entry.address,
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontFamily = FontFamily.Monospace,
                                        fontFeatureSettings = "tnum",
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Surface(
                                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                        shape = RoundedCornerShape(4.dp),
                                    ) {
                                        Text(
                                            text = if (entry.isIpv6) "AAAA" else "A",
                                            style = MaterialTheme.typography.labelSmall,
                                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                        )
                                    }
                                    if (entry.isFakeIp) {
                                        Surface(
                                            color = MaterialTheme.colorScheme.tertiaryContainer,
                                            shape = RoundedCornerShape(4.dp),
                                        ) {
                                            Text(
                                                text = "FakeIP",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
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

        // 3. Quick Connectivity Probes card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Outlined.Speed,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.diagnostics_connectivity_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    TextButton(
                        onClick = viewModel::runConnectivityProbes,
                        enabled = !state.connectivityTesting,
                    ) {
                        Text(stringResource(R.string.diagnostics_action_test_all))
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                state.probes.forEachIndexed { idx, probe ->
                    if (idx > 0) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = probe.name,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                            )
                            if (probe.error != null) {
                                Text(
                                    text = probe.error,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        when {
                            probe.loading -> {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            }

                            probe.reachable == true -> {
                                val label = if (probe.latencyMs != null) {
                                    "${probe.httpCode ?: 200} · ${probe.latencyMs}ms"
                                } else {
                                    "${probe.httpCode ?: 200}"
                                }
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelMedium.copy(
                                        fontFamily = FontFamily.Monospace,
                                        fontFeatureSettings = "tnum",
                                    ),
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }

                            probe.reachable == false -> {
                                val failLabel = when {
                                    probe.httpCode != null && probe.latencyMs != null -> "HTTP ${probe.httpCode} · ${probe.latencyMs}ms"
                                    probe.httpCode != null -> "HTTP ${probe.httpCode}"
                                    else -> stringResource(R.string.diagnostics_failed)
                                }
                                Text(
                                    text = failLabel,
                                    style = MaterialTheme.typography.labelMedium.copy(
                                        fontFamily = if (probe.httpCode != null) FontFamily.Monospace else FontFamily.Default,
                                        fontFeatureSettings = "tnum",
                                    ),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }

                            else -> {
                                Text(
                                    text = "—",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }

        // 4. Root TUN Kernel Capability Preflight card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.AdminPanelSettings,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.diagnostics_preflight_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val report = state.preflightReport
                        if (report != null && !state.preflightLoading) {
                            IconButton(
                                onClick = {
                                    val text = report.toPlainTextReport(
                                        labelForCheck = { checkId -> context.getString(preflightCheckLabelRes(checkId)) },
                                        labelForResult = { res -> context.getString(preflightResultLabelRes(res)) },
                                    )
                                    val copied = runCatching { clipboardText = text }.isSuccess
                                    Toast.makeText(
                                        context,
                                        if (copied) R.string.copied_to_clipboard else R.string.error_title,
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                },
                                modifier = Modifier.size(32.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.ContentCopy,
                                    contentDescription = stringResource(R.string.per_app_proxy_action_copy),
                                    modifier = Modifier.size(18.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        TextButton(
                            onClick = viewModel::runRootTunPreflight,
                            enabled = !state.preflightLoading,
                        ) {
                            if (state.preflightLoading) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            } else {
                                Text(stringResource(R.string.diagnostics_preflight_action))
                            }
                        }
                    }
                }
                val report = state.preflightReport
                if (report == null) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.diagnostics_preflight_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Spacer(modifier = Modifier.height(6.dp))
                    val resultColor = when (report.result) {
                        PreflightResult.PASSED -> MaterialTheme.colorScheme.primary
                        PreflightResult.PASSED_WITH_WARNINGS -> MaterialTheme.colorScheme.tertiary
                        PreflightResult.UNSUPPORTED -> MaterialTheme.colorScheme.error
                        PreflightResult.INCONCLUSIVE -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Text(
                        text = stringResource(preflightResultLabelRes(report.result)),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = resultColor,
                    )
                    val metaParts = buildList {
                        val kernelInfo = listOf(report.kernelRelease, report.architecture)
                            .filter { it.isNotBlank() }
                            .joinToString(" / ")
                        if (kernelInfo.isNotBlank()) add(kernelInfo)
                        add(
                            stringResource(
                                R.string.diagnostics_preflight_summary,
                                report.passCount,
                                report.warnCount,
                                report.failCount,
                            ),
                        )
                    }
                    Text(
                        text = metaParts.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    report.findings.forEachIndexed { idx, finding ->
                        if (idx > 0) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(preflightCheckLabelRes(finding.id)),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                )
                                if (finding.detail.isNotBlank()) {
                                    Text(
                                        text = finding.detail,
                                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            val (badgeBg, badgeFg) = when (finding.status) {
                                PreflightStatus.PASS ->
                                    MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
                                PreflightStatus.WARN ->
                                    MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
                                PreflightStatus.FAIL ->
                                    MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
                                PreflightStatus.UNKNOWN ->
                                    MaterialTheme.colorScheme.surfaceContainerHighest to MaterialTheme.colorScheme.onSurfaceVariant
                            }
                            Surface(color = badgeBg, shape = RoundedCornerShape(4.dp)) {
                                Text(
                                    text = finding.status.name,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = badgeFg,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        // 5. FCM Push Diagnostics shortcut
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        ) {
            ListItem(
                headlineContent = {
                    Text(
                        stringResource(R.string.diagnostics_fcm_title),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                },
                supportingContent = {
                    Text(
                        stringResource(R.string.diagnostics_fcm_summary),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                leadingContent = {
                    Icon(
                        imageVector = Icons.Outlined.NotificationsActive,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                },
                trailingContent = {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable {
                        if (!openFcmDiagnostics(context)) {
                            Toast.makeText(
                                context,
                                R.string.diagnostics_fcm_unavailable,
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            )
        }
    }
}

private fun preflightResultLabelRes(result: PreflightResult): Int = when (result) {
    PreflightResult.PASSED -> R.string.diagnostics_preflight_result_passed
    PreflightResult.PASSED_WITH_WARNINGS -> R.string.diagnostics_preflight_result_warnings
    PreflightResult.UNSUPPORTED -> R.string.diagnostics_preflight_result_unsupported
    PreflightResult.INCONCLUSIVE -> R.string.diagnostics_preflight_result_inconclusive
}

private fun preflightCheckLabelRes(id: PreflightCheckId): Int = when (id) {
    PreflightCheckId.ROOT_ACCESS -> R.string.diagnostics_preflight_check_root
    PreflightCheckId.TUN_DEVICE -> R.string.diagnostics_preflight_check_tun
    PreflightCheckId.IPTABLES -> R.string.diagnostics_preflight_check_iptables
    PreflightCheckId.IPTABLES_RESTORE -> R.string.diagnostics_preflight_check_iptables_restore
    PreflightCheckId.IP6TABLES -> R.string.diagnostics_preflight_check_ip6tables
    PreflightCheckId.AUTO_REDIRECT -> R.string.diagnostics_preflight_check_auto_redirect
    PreflightCheckId.IPV6_POLICY_ROUTE -> R.string.diagnostics_preflight_check_ipv6_route
    PreflightCheckId.RESIDUAL_STATE -> R.string.diagnostics_preflight_check_residual
}

internal fun openFcmDiagnostics(context: Context): Boolean {
    val intent = Intent().apply {
        component = ComponentName("com.google.android.gms", "com.google.android.gms.gcm.GcmDiagnostics")
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return runCatching {
        context.startActivity(intent)
        true
    }.getOrDefault(false)
}
