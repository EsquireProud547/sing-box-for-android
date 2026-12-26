package io.nekohasekai.sfa.compose.screen.override

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import io.nekohasekai.sfa.database.OverrideItem
import io.nekohasekai.sfa.override.YamlJsonCodec
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

internal const val MAX_OVERRIDE_IMPORT_BYTES = 2 * 1024 * 1024

internal data class OverrideDraft(
    val name: String = "",
    val type: String = OverrideItem.TYPE_JS,
    val remoteUrl: String = "",
    val content: String? = null,
)

internal object OverrideDraftStore {
    @Volatile
    private var pending: OverrideDraft? = null

    fun put(draft: OverrideDraft) {
        pending = draft
    }

    fun consume(): OverrideDraft? {
        val current = pending
        pending = null
        return current
    }

    fun clear() {
        pending = null
    }
}

private val YAML_KEY_REGEX = Regex("^[+\\-]?[A-Za-z0-9_.-]+[+!]?\\s*:")
private val STRIPPABLE_EXTENSIONS = setOf("js", "mjs", "cjs", "yaml", "yml", "json", "jsonc", "txt")

internal fun detectOverrideType(sourceHint: String?, content: String): String {
    if (!sourceHint.isNullOrBlank()) {
        val cleanHint = sourceHint
            .substringBefore('#')
            .substringBefore('?')
            .trim()
            .lowercase()
        when {
            cleanHint.endsWith(".js") || cleanHint.endsWith(".mjs") || cleanHint.endsWith(".cjs") ->
                return OverrideItem.TYPE_JS
            cleanHint.endsWith(".yaml") || cleanHint.endsWith(".yml") ->
                return OverrideItem.TYPE_YAML
            cleanHint.endsWith(".json") || cleanHint.endsWith(".jsonc") ->
                return OverrideItem.TYPE_JSON
        }
    }

    val trimmed = content.trim()
    if (trimmed.isEmpty()) {
        return OverrideItem.TYPE_JS
    }
    if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
        return OverrideItem.TYPE_JSON
    }
    if (trimmed.startsWith("{") || trimmed.startsWith("//") || trimmed.startsWith("/*")) {
        val jsoncStripped = runCatching {
            YamlJsonCodec.stripJsonCommentsAndTrailingCommas(trimmed).trim()
        }.getOrNull()
        if (jsoncStripped != null && jsoncStripped.startsWith("{") && jsoncStripped.endsWith("}")) {
            return OverrideItem.TYPE_JSON
        }
    }
    if (
        trimmed.contains("function main") ||
        trimmed.contains("function ") ||
        trimmed.contains("=>") ||
        trimmed.contains("const ") ||
        trimmed.contains("let ") ||
        trimmed.contains("var ") ||
        trimmed.contains("export ")
    ) {
        return OverrideItem.TYPE_JS
    }
    val hasYamlKey = trimmed.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") }
        .any { YAML_KEY_REGEX.containsMatchIn(it) }
    if (hasYamlKey) {
        return OverrideItem.TYPE_YAML
    }
    return OverrideItem.TYPE_JS
}

internal fun extractOverrideNameFromFileName(fileName: String?): String {
    if (fileName.isNullOrBlank()) return ""
    val base = fileName.substringAfterLast('/').trim()
    if (base.isEmpty()) return ""
    val dotIndex = base.lastIndexOf('.')
    if (dotIndex > 0) {
        val ext = base.substring(dotIndex + 1).lowercase()
        if (ext in STRIPPABLE_EXTENSIONS) {
            return base.substring(0, dotIndex).trim()
        }
    }
    return base
}

internal fun extractOverrideNameFromUrl(url: String): String = runCatching {
    val uri = URI(url.trim())
    val lastSegment = uri.rawPath
        ?.trimEnd('/')
        ?.substringAfterLast('/')
        ?.takeIf { it.isNotBlank() }
    if (lastSegment != null) {
        val decoded = URLDecoder.decode(lastSegment, StandardCharsets.UTF_8.name())
        val extracted = extractOverrideNameFromFileName(decoded)
        if (extracted.isNotBlank()) {
            return@runCatching extracted
        }
    }
    uri.host.orEmpty()
}.getOrDefault("")

internal fun queryDisplayName(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
            cursor.getString(0)?.takeIf { it.isNotBlank() }
        } else {
            null
        }
    }
}.getOrNull() ?: uri.lastPathSegment
