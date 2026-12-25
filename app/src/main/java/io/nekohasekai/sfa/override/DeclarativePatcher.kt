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
    private val tagKeyedSections = setOf(
        "inbounds",
        "outbounds",
        "servers",
        "rule_set",
        "endpoints",
        "services",
    )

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
                    result[targetKey] = combineArray(targetKey, existing, toPrepend, prepend = true)
                }
                rawKey.endsWith("-start") && rawKey.length > 6 -> {
                    val targetKey = rawKey.removeSuffix("-start")
                    val existing = asJsonArray(result[targetKey])
                    val toPrepend = patchValue as? JsonArray ?: JsonArray(listOf(patchValue))
                    result[targetKey] = combineArray(targetKey, existing, toPrepend, prepend = true)
                }
                rawKey.endsWith("+") && rawKey.length > 1 -> {
                    val targetKey = rawKey.dropLast(1)
                    val existing = asJsonArray(result[targetKey])
                    val toAppend = patchValue as? JsonArray ?: JsonArray(listOf(patchValue))
                    result[targetKey] = combineArray(targetKey, existing, toAppend, prepend = false)
                }
                rawKey.endsWith("-end") && rawKey.length > 4 -> {
                    val targetKey = rawKey.removeSuffix("-end")
                    val existing = asJsonArray(result[targetKey])
                    val toAppend = patchValue as? JsonArray ?: JsonArray(listOf(patchValue))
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

    private fun mergeValue(key: String, existing: JsonElement?, patchValue: JsonElement): JsonElement {
        if (existing is JsonObject && patchValue is JsonObject) {
            return applyPatch(existing, patchValue)
        }
        if (existing is JsonArray && patchValue is JsonArray && shouldMergeByTag(key, patchValue)) {
            return mergeTagKeyedArray(existing, patchValue)
        }
        return patchValue
    }

    private fun combineArray(
        key: String,
        existing: JsonArray,
        patchItems: JsonArray,
        prepend: Boolean,
    ): JsonArray {
        if (!shouldMergeByTag(key, patchItems)) {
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
                cleanedPatchItems.add(JsonObject(obj.filterKeys { it != "_delete" && it != "_replace" }))
            } else {
                cleanedPatchItems.add(obj)
            }
        }
        // Patch items win on tag collisions so prepending/appending cannot create duplicate tags.
        val filteredExisting = existing.filter { elem ->
            val tag = ((elem as? JsonObject)?.get("tag") as? JsonPrimitive)?.contentOrNull
            tag == null || tag !in patchTags
        }
        return JsonArray(if (prepend) cleanedPatchItems + filteredExisting else filteredExisting + cleanedPatchItems)
    }

    private fun shouldMergeByTag(key: String, patchArray: JsonArray): Boolean {
        if (key in tagKeyedSections) {
            return patchArray.all { it is JsonObject && it["tag"] != null }
        }
        return patchArray.isNotEmpty() && patchArray.all { it is JsonObject && it["tag"] != null }
    }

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
                    if (idx >= 0) merged[idx] = cleanedPatch else merged.add(cleanedPatch)
                }
                idx >= 0 -> {
                    val baseObj = merged[idx] as? JsonObject
                    merged[idx] = if (baseObj != null) applyPatch(baseObj, cleanedPatch) else cleanedPatch
                }
                else -> merged.add(cleanedPatch)
            }
        }
        return JsonArray(merged)
    }
}
