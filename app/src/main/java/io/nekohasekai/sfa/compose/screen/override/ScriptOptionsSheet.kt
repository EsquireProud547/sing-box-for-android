package io.nekohasekai.sfa.compose.screen.override

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.nekohasekai.sfa.R
import io.nekohasekai.sfa.bg.ServiceTransitions
import io.nekohasekai.sfa.database.OverrideItem
import io.nekohasekai.sfa.database.OverrideManager
import io.nekohasekai.sfa.override.JsOverrideEngine
import io.nekohasekai.sfa.override.ScriptMetadata
import io.nekohasekai.sfa.utils.DiagnosticRedaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

private val scriptOptionsSaveMutexes = ConcurrentHashMap<Long, Mutex>()
private val scriptOptionsSaveVersions = ConcurrentHashMap<Long, AtomicLong>()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScriptOptionsSheet(
    item: OverrideItem,
    onDismiss: () -> Unit,
    onOptionsUpdated: () -> Unit,
) {
    val context = LocalContext.current
    val saveMutex = remember(item.id) { scriptOptionsSaveMutexes.computeIfAbsent(item.id) { Mutex() } }
    val saveVersion = remember(item.id) { scriptOptionsSaveVersions.computeIfAbsent(item.id) { AtomicLong(0L) } }
    var metadata by remember { mutableStateOf<ScriptMetadata?>(null) }
    val optionValues = remember { mutableStateMapOf<String, Boolean>() }

    fun persistSnapshot() {
        val version = saveVersion.incrementAndGet()
        val snapshot = optionValues.toMap()
        val serializedOptions = JsonObject(snapshot.mapValues { JsonPrimitive(it.value) }).toString()
        val itemId = item.id
        val appContext = context.applicationContext
        // Persist on ServiceTransitions.scope so immediately dismissing the sheet after toggling
        // never cancels the database write.
        ServiceTransitions.scope.launch {
            var persisted = false
            var saveError: Throwable? = null
            saveMutex.withLock {
                // Skip superseded snapshots if concurrent coroutines enter the mutex out of order.
                if (version != saveVersion.get()) return@withLock
                persisted = try {
                    val latest = OverrideManager.get(itemId) ?: return@withLock
                    OverrideManager.update(latest.copy(scriptOptionsJson = serializedOptions)) > 0
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    saveError = t
                    false
                }
            }
            if (persisted) {
                withContext(Dispatchers.Main) { onOptionsUpdated() }
            } else if (saveError != null) {
                val err = saveError!!
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        appContext,
                        DiagnosticRedaction.formatThrowable(err),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }

    LaunchedEffect(item.id) {
        val (meta, savedMap) = withContext(Dispatchers.IO) {
            saveMutex.withLock {
                val latest = OverrideManager.get(item.id) ?: item
                val content = OverrideManager.readContent(latest)
                val extracted = JsOverrideEngine.extractScriptOptions(content)
                val saved = runCatching {
                    Json.parseToJsonElement(latest.scriptOptionsJson) as? JsonObject
                }.getOrNull()
                val map = mutableMapOf<String, Boolean>()
                for (opt in extracted.options) {
                    val savedVal = (saved?.get(opt.key) as? JsonPrimitive)?.booleanOrNull
                    map[opt.key] = savedVal ?: opt.defaultValue
                }
                extracted to map
            }
        }
        optionValues.clear()
        optionValues.putAll(savedMap)
        metadata = meta
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
        ) {
            Text(
                text = "${item.name} · ${stringResource(R.string.override_script_options)}",
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 12.dp),
            )

            val meta = metadata
            if (meta == null) {
                Text(
                    text = stringResource(R.string.override_loading),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 16.dp),
                )
            } else if (meta.options.isEmpty()) {
                Text(
                    text = stringResource(R.string.override_no_switches),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 16.dp),
                )
            } else {
                val policyOpts = meta.options.filter { it.group == "policy" }
                val otherOpts = meta.options.filter { it.group != "policy" }

                if (policyOpts.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.override_policy_groups),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    ) {
                        Column {
                            policyOpts.forEach { opt ->
                                OptionSwitchRow(
                                    key = opt.key,
                                    checked = optionValues[opt.key] ?: opt.defaultValue,
                                    onToggle = { newVal ->
                                        optionValues[opt.key] = newVal
                                        persistSnapshot()
                                    },
                                )
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                }

                if (otherOpts.isNotEmpty()) {
                    if (policyOpts.isNotEmpty()) {
                        Text(
                            text = stringResource(R.string.override_other_options),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    ) {
                        Column {
                            otherOpts.forEach { opt ->
                                OptionSwitchRow(
                                    key = opt.key,
                                    checked = optionValues[opt.key] ?: opt.defaultValue,
                                    onToggle = { newVal ->
                                        optionValues[opt.key] = newVal
                                        persistSnapshot()
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OptionSwitchRow(
    key: String,
    checked: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    ListItem(
        headlineContent = { Text(key, style = MaterialTheme.typography.bodyLarge) },
        trailingContent = {
            Switch(checked = checked, onCheckedChange = onToggle)
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}
