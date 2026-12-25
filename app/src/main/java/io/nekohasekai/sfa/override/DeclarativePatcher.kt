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
    fun applyPatch(base: JsonObject, patch: JsonObject): JsonObject {
        val result = LinkedHashMap<String, JsonElement>(base)
        for ((rawKey, patchValue) in patch) {
            when {
                rawKey.startsWith("-") && rawKey.length > 1 -> {
                    val targetKey = rawKey.substring(1)
                    val shouldDelete = (patchValue as? JsonPrimitive)?.booleanOrNull == true || patchValue is JsonNull
                    if (shouldDelete) {
                        result.remove(targetKey)
                    }
                }
                rawKey.endsWith("!") && rawKey.length > 1 -> {
                    val targetKey = rawKey.dropLast(1)
                    result[targetKey] = patchValue
                }
                rawKey.endsWith("-force") && rawKey.length > 6 -> {
                    val targetKey = rawKey.removeSuffix("-force")
                    result[targetKey] = patchValue
                }
                rawKey.startsWith("+") && rawKey.length > 1 -> {
                    val targetKey = rawKey.substring(1)
                    val existing = asJsonArray(result[targetKey])
                    val toPrepend = patchValue as? JsonArray ?: JsonArray(listOf(patchValue))
                    result[targetKey] = combineArray(existing, toPrepend, prepend = true)
                }
                rawKey.endsWith("-start") && rawKey.length > 6 -> {
                    val targetKey = rawKey.removeSuffix("-start")
                    val existing = asJsonArray(result[targetKey])
                    val toPrepend = patchValue as? JsonArray ?: JsonArray(listOf(patchValue))
                    result[targetKey] = combineArray(existing, toPrepend, prepend = true)
                }
                rawKey.endsWith("+") && rawKey.length > 1 -> {
                    val targetKey = rawKey.dropLast(1)
                    val existing = asJsonArray(result[targetKey])
                    val toAppend = patchValue as? JsonArray ?: JsonArray(listOf(patchValue))
                    result[targetKey] = combineArray(existing, toAppend, prepend = false)
                }
                rawKey.endsWith("-end") && rawKey.length > 4 -> {
                    val targetKey = rawKey.removeSuffix("-end")
                    val existing = asJsonArray(result[targetKey])
                    val toAppend = patchValue as? JsonArray ?: JsonArray(listOf(patchValue))
                    result[targetKey] = combineArray(existing, toAppend, prepend = false)
                }
                else -> {
                    val existing = result[rawKey]
                    result[rawKey] = mergeValue(existing, patchValue)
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

    private fun mergeValue(existing: JsonElement?, patchValue: JsonElement): JsonElement {
        if (patchValue is JsonObject) {
            // Always run applyPatch so key modifiers (+, -, !, -force, -start, -end) are evaluated
            // even when creating a brand new nested object where existing is null or non-object.
            return applyPatch(existing as? JsonObject ?: JsonObject(emptyMap()), patchValue)
        }
        if (patchValue is JsonArray && shouldMergeByTag(patchValue)) {
            return mergeTagKeyedArray(existing as? JsonArray ?: JsonArray(emptyList()), patchValue)
        }
        return patchValue
    }

    private fun combineArray(
        existing: JsonArray,
        patchItems: JsonArray,
        prepend: Boolean,
    ): JsonArray {
        if (!shouldMergeByTag(patchItems)) {
            return if (prepend) JsonArray(patchItems + existing) else JsonArray(existing + patchItems)
        }
        val patchTags = HashSet<String>()
        val cleanedPatchItems = ArrayList<JsonElement>(patchItems.size)
        for (elem in patchItems) {
            val obj = elem as? JsonObject
            if (obj == null) {
                cleanedPatchItems.add(elem)
                continue
            }
            val tag = (obj["tag"] as? JsonPrimitive)?.contentOrNull
            if (tag != null) {
                patchTags.add(tag)
            }
            val isDelete = (obj["_delete"] as? JsonPrimitive)?.booleanOrNull == true
            if (isDelete) {
                continue
            }
            if (obj.containsKey("_delete") || obj.containsKey("_replace")) {
                val stripped = JsonObject(obj.filterKeys { it != "_delete" && it != "_replace" })
                cleanedPatchItems.add(applyPatch(JsonObject(emptyMap()), stripped))
            } else {
                cleanedPatchItems.add(applyPatch(JsonObject(emptyMap()), obj))
            }
        }
        // Patch items win on tag collisions so prepending/appending cannot create duplicate tags.
        val filteredExisting = existing.filter { elem ->
            val tag = ((elem as? JsonObject)?.get("tag") as? JsonPrimitive)?.contentOrNull
            tag == null || tag !in patchTags
        }
        return JsonArray(if (prepend) cleanedPatchItems + filteredExisting else filteredExisting + cleanedPatchItems)
    }

    private fun shouldMergeByTag(patchArray: JsonArray): Boolean = patchArray.isNotEmpty() &&
        patchArray.all { it is JsonObject && (it["tag"] as? JsonPrimitive)?.contentOrNull != null }

    private fun mergeTagKeyedArray(existing: JsonArray, patchArray: JsonArray): JsonArray {
        val merged = existing.toMutableList()
        for (patchElem in patchArray) {
            val patchObj = patchElem as? JsonObject ?: continue
            val tag = (patchObj["tag"] as? JsonPrimitive)?.contentOrNull ?: continue
            val idx = merged.indexOfFirst {
                ((it as? JsonObject)?.get("tag") as? JsonPrimitive)?.contentOrNull == tag
            }
            val isDelete = (patchObj["_delete"] as? JsonPrimitive)?.booleanOrNull == true
            val isReplace = (patchObj["_replace"] as? JsonPrimitive)?.booleanOrNull == true
            val cleanedPatch = if (patchObj.containsKey("_delete") || patchObj.containsKey("_replace")) {
                JsonObject(patchObj.filterKeys { it != "_delete" && it != "_replace" })
            } else {
                patchObj
            }
            when {
                isDelete -> {
                    if (idx >= 0) merged.removeAt(idx)
                }
                isReplace -> {
                    val normalized = applyPatch(JsonObject(emptyMap()), cleanedPatch)
                    if (idx >= 0) merged[idx] = normalized else merged.add(normalized)
                }
                idx >= 0 -> {
                    val baseObj = merged[idx] as? JsonObject
                    merged[idx] = applyPatch(baseObj ?: JsonObject(emptyMap()), cleanedPatch)
                }
                else -> merged.add(applyPatch(JsonObject(emptyMap()), cleanedPatch))
            }
        }
        return JsonArray(merged)
    }
}
