package io.nekohasekai.sfa.override

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * Applies declarative YAML/JSON patches to a sing-box [JsonObject] configuration.
 *
 * Supported key modifiers:
 * - `-key`: deletes `key` from target object (when value is true or null)
 * - `key!` or `key-force`: replaces `key` completely without merging
 * - `+key` or `key-start`: prepends array elements to target array at `key`
 * - `key+` or `key-end`: appends array elements to target array at `key`
 * - Plain `key`:
 *   - Object + Object -> recursive merge
 *   - Tag-keyed sing-box arrays (`inbounds`, `outbounds`, `servers`, `rule_set`, `endpoints`, `services`)
 *     or arrays whose patch items contain `"tag"` -> tag-aware merge (supports `_delete: true` and `_replace: true`)
 *   - Otherwise -> replaces target value
 */
object DeclarativePatcher {
    private val TAG_KEYED_ARRAY_KEYS = setOf(
        "inbounds",
        "outbounds",
        "servers",
        "rule_set",
        "endpoints",
        "services",
        "http_clients",
        "certificate_providers",
    )

    // Keys whose child object holds arbitrary user key-value pairs (HTTP headers, host maps, env)
    // where keys ending in -end / -start / -force / ! / + or starting with - must be preserved literally.
    private val FREE_FORM_MAP_KEYS = setOf(
        "headers",
        "hosts",
        "predefined",
        "predefined_hosts",
        "env",
        "metadata",
    )

    fun applyPatch(base: JsonObject, patch: JsonObject): JsonObject {
        val result = LinkedHashMap<String, JsonElement>(base)
        for ((rawKey, patchValue) in patch) {
            when {
                rawKey.startsWith("-") && rawKey.length > 1 &&
                    (patchValue is JsonNull || (patchValue as? JsonPrimitive)?.booleanOrNull != null) -> {
                    val targetKey = rawKey.substring(1)
                    val shouldDelete = patchValue is JsonNull || patchValue.booleanOrNull == true
                    if (shouldDelete) {
                        result.remove(targetKey)
                    }
                }
                rawKey.endsWith("!") && rawKey.length > 1 -> {
                    val targetKey = rawKey.dropLast(1)
                    result[targetKey] = normalizeValue(patchValue, preserveFreeFormKeys = targetKey in FREE_FORM_MAP_KEYS)
                }
                rawKey.endsWith("-force") && rawKey.length > 6 -> {
                    val targetKey = rawKey.removeSuffix("-force")
                    result[targetKey] = normalizeValue(patchValue, preserveFreeFormKeys = targetKey in FREE_FORM_MAP_KEYS)
                }
                rawKey.startsWith("+") && rawKey.length > 1 -> {
                    val targetKey = rawKey.substring(1)
                    val existing = asJsonArray(result[targetKey])
                    val toPrepend = asJsonArray(patchValue)
                    result[targetKey] = combineArray(targetKey, existing, toPrepend, prepend = true)
                }
                rawKey.endsWith("-start") && rawKey.length > 6 -> {
                    val targetKey = rawKey.removeSuffix("-start")
                    val existing = asJsonArray(result[targetKey])
                    val toPrepend = asJsonArray(patchValue)
                    result[targetKey] = combineArray(targetKey, existing, toPrepend, prepend = true)
                }
                rawKey.endsWith("+") && rawKey.length > 1 -> {
                    val targetKey = rawKey.dropLast(1)
                    val existing = asJsonArray(result[targetKey])
                    val toAppend = asJsonArray(patchValue)
                    result[targetKey] = combineArray(targetKey, existing, toAppend, prepend = false)
                }
                rawKey.endsWith("-end") && rawKey.length > 4 -> {
                    val targetKey = rawKey.removeSuffix("-end")
                    val existing = asJsonArray(result[targetKey])
                    val toAppend = asJsonArray(patchValue)
                    result[targetKey] = combineArray(targetKey, existing, toAppend, prepend = false)
                }
                else -> {
                    val existing = result[rawKey]
                    result[rawKey] = mergeValue(rawKey, existing, patchValue)
                }
            }
        }
        return JsonObject(result)
    }

    private fun asJsonArray(element: JsonElement?): JsonArray = when (element) {
        is JsonArray -> element
        null, is JsonNull -> JsonArray(emptyList())
        else -> JsonArray(listOf(element))
    }

    private fun applyFreeFormMapMerge(base: JsonObject, patch: JsonObject): JsonObject {
        val result = LinkedHashMap<String, JsonElement>(base)
        for ((k, v) in patch) {
            if (k == "_delete" || k == "_replace") continue
            result[k] = normalizeValue(v, preserveFreeFormKeys = true)
        }
        return JsonObject(result)
    }

    private fun normalizeValue(value: JsonElement, preserveFreeFormKeys: Boolean = false): JsonElement = when (value) {
        is JsonObject -> {
            val cleaned = if (value.containsKey("_delete") || value.containsKey("_replace")) {
                JsonObject(value.filterKeys { it != "_delete" && it != "_replace" })
            } else {
                value
            }
            if (preserveFreeFormKeys) {
                applyFreeFormMapMerge(JsonObject(emptyMap()), cleaned)
            } else {
                applyPatch(JsonObject(emptyMap()), cleaned)
            }
        }
        is JsonArray -> {
            val normalized = ArrayList<JsonElement>(value.size)
            for (elem in value) {
                val obj = elem as? JsonObject
                if (obj != null && (obj["_delete"] as? JsonPrimitive)?.booleanOrNull == true) {
                    continue
                }
                normalized.add(normalizeValue(elem, preserveFreeFormKeys = preserveFreeFormKeys))
            }
            JsonArray(normalized)
        }
        else -> value
    }

    private fun mergeValue(key: String, existing: JsonElement?, patchValue: JsonElement): JsonElement {
        if (patchValue is JsonObject) {
            if (key in FREE_FORM_MAP_KEYS) {
                return applyFreeFormMapMerge(existing as? JsonObject ?: JsonObject(emptyMap()), patchValue)
            }
            // Always run applyPatch so key modifiers (+, -, !, -force, -start, -end) are evaluated
            // even when creating a brand new nested object where existing is null or non-object.
            return applyPatch(existing as? JsonObject ?: JsonObject(emptyMap()), patchValue)
        }
        if (patchValue is JsonArray && shouldMergeByTag(key, existing as? JsonArray, patchValue)) {
            return mergeTagKeyedArray(existing as? JsonArray ?: JsonArray(emptyList()), patchValue)
        }
        return normalizeValue(patchValue, preserveFreeFormKeys = key in FREE_FORM_MAP_KEYS)
    }

    private fun extractTagKeys(obj: JsonObject): Set<String> = when (val tagElem = obj["tag"]) {
        is JsonPrimitive -> tagElem.contentOrNull?.let { setOf(it) } ?: emptySet()
        is JsonArray -> tagElem.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet()
        else -> emptySet()
    }

    private fun combineArray(
        key: String,
        existing: JsonArray,
        patchItems: JsonArray,
        prepend: Boolean,
    ): JsonArray {
        if (!shouldMergeByTag(key, existing, patchItems)) {
            val normalizedItems = (normalizeValue(patchItems) as? JsonArray) ?: patchItems
            return if (prepend) JsonArray(normalizedItems + existing) else JsonArray(existing + normalizedItems)
        }
        val patchTags = HashSet<String>()
        val cleanedPatchItems = ArrayList<JsonElement>(patchItems.size)
        for (elem in patchItems) {
            val obj = elem as? JsonObject
            if (obj == null) {
                cleanedPatchItems.add(elem)
                continue
            }
            val itemTags = extractTagKeys(obj)
            patchTags.addAll(itemTags)
            val isDelete = (obj["_delete"] as? JsonPrimitive)?.booleanOrNull == true
            if (itemTags.isNotEmpty()) {
                // Later entries with the same tag (including _delete: true) supersede earlier ones in the same patch array.
                cleanedPatchItems.removeAll { prev ->
                    val prevObj = prev as? JsonObject ?: return@removeAll false
                    extractTagKeys(prevObj).any { it in itemTags }
                }
            }
            if (isDelete) {
                continue
            }
            cleanedPatchItems.add(normalizeValue(obj))
        }
        // Patch items win on tag collisions (supporting both string and 1.15 array-form multi-tag)
        // so prepending/appending cannot create duplicate tags.
        val filteredExisting = existing.filter { elem ->
            val existingObj = elem as? JsonObject ?: return@filter true
            val existingTags = extractTagKeys(existingObj)
            existingTags.isEmpty() || existingTags.none { it in patchTags }
        }
        return JsonArray(if (prepend) cleanedPatchItems + filteredExisting else filteredExisting + cleanedPatchItems)
    }

    private fun shouldMergeByTag(
        key: String,
        existing: JsonArray?,
        patchArray: JsonArray,
    ): Boolean {
        if (patchArray.isEmpty()) return false
        // Sing-box selector/urltest `outbounds` lists contain string tags and/or 1.15 object-form
        // OutboundReference entries (without `type`/`_delete`/`_replace`). Never treat a list
        // containing primitives as a tag-keyed definition array.
        if (patchArray.any { it !is JsonObject }) return false
        if (existing != null && existing.any { it !is JsonObject }) return false
        if (patchArray.all { it is JsonObject && extractTagKeys(it).isNotEmpty() }) {
            // For `outbounds`, distinguish selector/urltest OutboundReference objects (no `type`,
            // `_delete`, `_replace`) from top-level outbound definitions when existing is empty
            // or already looks like definitions.
            if (key == "outbounds") {
                val hasDefinitionOrDirective = patchArray.any { elem ->
                    val obj = elem as? JsonObject ?: return@any false
                    obj.containsKey("type") || obj.containsKey("_delete") || obj.containsKey("_replace")
                }
                val existingLooksLikeDefinitions = existing != null && existing.isNotEmpty() && existing.all { elem ->
                    (elem as? JsonObject)?.containsKey("type") == true
                }
                if (!hasDefinitionOrDirective && !existingLooksLikeDefinitions) {
                    return false
                }
            }
            return true
        }
        // Support mixed tag arrays (e.g. sing-box 1.15 array-form multi-tag rule_set alongside
        // string-tag items, or partial _delete/_replace patches in known sing-box tag arrays).
        val hasTagOrDirective = patchArray.any { elem ->
            val obj = elem as? JsonObject ?: return@any false
            extractTagKeys(obj).isNotEmpty() ||
                obj.containsKey("_delete") ||
                obj.containsKey("_replace")
        }
        return hasTagOrDirective && key in TAG_KEYED_ARRAY_KEYS
    }

    private fun mergeTagKeyedArray(existing: JsonArray, patchArray: JsonArray): JsonArray {
        val merged = existing.toMutableList()
        for (patchElem in patchArray) {
            val patchObj = patchElem as? JsonObject
            if (patchObj == null) {
                merged.add(patchElem)
                continue
            }
            val isDelete = (patchObj["_delete"] as? JsonPrimitive)?.booleanOrNull == true
            val isReplace = (patchObj["_replace"] as? JsonPrimitive)?.booleanOrNull == true
            val cleanedPatch = if (patchObj.containsKey("_delete") || patchObj.containsKey("_replace")) {
                JsonObject(patchObj.filterKeys { it != "_delete" && it != "_replace" })
            } else {
                patchObj
            }
            val patchTags = extractTagKeys(patchObj)
            val matchingIndices = if (patchTags.isNotEmpty()) {
                merged.indices.filter { i ->
                    val existingObj = merged[i] as? JsonObject ?: return@filter false
                    val existingTags = extractTagKeys(existingObj)
                    existingTags.isNotEmpty() && existingTags.any { it in patchTags }
                }
            } else {
                emptyList()
            }
            when {
                isDelete -> {
                    for (i in matchingIndices.asReversed()) {
                        merged.removeAt(i)
                    }
                }
                isReplace -> {
                    val normalized = applyPatch(JsonObject(emptyMap()), cleanedPatch)
                    if (matchingIndices.isNotEmpty()) {
                        merged[matchingIndices.first()] = normalized
                        for (i in matchingIndices.drop(1).asReversed()) {
                            merged.removeAt(i)
                        }
                    } else {
                        merged.add(normalized)
                    }
                }
                matchingIndices.isNotEmpty() -> {
                    val firstIdx = matchingIndices.first()
                    val baseObj = merged[firstIdx] as? JsonObject
                    val baseTagElem = baseObj?.get("tag")
                    val existingTags = baseObj?.let(::extractTagKeys).orEmpty()
                    val patchForMerge = if (
                        baseTagElem is JsonArray &&
                        existingTags.size > patchTags.size &&
                        existingTags.containsAll(patchTags) &&
                        !cleanedPatch.containsKey("tag!") &&
                        !cleanedPatch.containsKey("tag-force")
                    ) {
                        // Preserve sibling tags on a sing-box 1.15 multi-tag entry when a patch
                        // targets a subset of its tags for property updates.
                        JsonObject(cleanedPatch.filterKeys { it != "tag" })
                    } else {
                        cleanedPatch
                    }
                    merged[firstIdx] = applyPatch(baseObj ?: JsonObject(emptyMap()), patchForMerge)
                    for (i in matchingIndices.drop(1).asReversed()) {
                        merged.removeAt(i)
                    }
                }
                else -> merged.add(applyPatch(JsonObject(emptyMap()), cleanedPatch))
            }
        }
        return JsonArray(merged)
    }
}
