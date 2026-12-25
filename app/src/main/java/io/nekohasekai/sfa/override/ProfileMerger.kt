package io.nekohasekai.sfa.override

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.security.MessageDigest

object ProfileMerger {
    private val groupTypes = setOf("selector", "urltest")

    // dns outbound was removed in sing-box 1.13.0.
    private val builtInTypes = setOf("direct", "block")

    fun merge(
        profiles: List<Pair<String, String>>,
        addPrefix: Boolean = true,
        deduplicate: Boolean = true,
    ): String {
        require(profiles.size >= 2) { "At least two profiles are required to merge" }

        val parsed = profiles.map { (name, raw) ->
            name to YamlJsonCodec.parseConfigToJsonObject(raw)
        }
        val base = LinkedHashMap<String, JsonElement>(parsed.first().second)

        val mergedOutbounds = mutableListOf<JsonObject>()
        val seenFingerprints = HashMap<String, String>() // fingerprint -> kept tag
        val keptNodeTags = mutableListOf<String>()
        val usedTags = HashSet<String>()
        val builtInTags = HashSet<String>()

        // Preserve base built-in outbounds (direct, block, dns)
        val baseOutbounds = (parsed.first().second["outbounds"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject } ?: emptyList()
        val existingGroups = baseOutbounds.filter {
            ((it["type"] as? JsonPrimitive)?.contentOrNull) in groupTypes
        }
        val groupTags = existingGroups.mapNotNull {
            (it["tag"] as? JsonPrimitive)?.contentOrNull
        }.toSet()
        val endpointTags = (parsed.first().second["endpoints"] as? JsonArray)
            ?.mapNotNull { ((it as? JsonObject)?.get("tag") as? JsonPrimitive)?.contentOrNull }
            ?.toSet() ?: emptySet()
        usedTags.addAll(groupTags)
        usedTags.addAll(endpointTags)

        for (ob in baseOutbounds) {
            val type = (ob["type"] as? JsonPrimitive)?.contentOrNull ?: continue
            val tag = (ob["tag"] as? JsonPrimitive)?.contentOrNull ?: continue
            if (type in builtInTypes) {
                mergedOutbounds.add(ob)
                usedTags.add(tag)
                builtInTags.add(tag)
            }
        }

        // Collect proxy nodes from all profiles (two-pass per profile to rewrite detour references)
        val baseTagRenameMap = HashMap<String, String>()
        for ((profileIdx, pair) in parsed.withIndex()) {
            val (profileName, obj) = pair
            val outbounds = (obj["outbounds"] as? JsonArray)
                ?.mapNotNull { it as? JsonObject } ?: continue
            val profileTagMap = HashMap<String, String>()
            val profilePendingNodes = mutableListOf<Pair<String, JsonObject>>()

            for (ob in outbounds) {
                val type = (ob["type"] as? JsonPrimitive)?.contentOrNull ?: continue
                val originalTag = (ob["tag"] as? JsonPrimitive)?.contentOrNull ?: continue
                if (type in builtInTypes || type in groupTypes) continue

                val fp = if (deduplicate) fingerprint(ob) else null
                if (fp != null) {
                    val existingKeptTag = seenFingerprints[fp]
                    if (existingKeptTag != null) {
                        profileTagMap[originalTag] = existingKeptTag
                        continue
                    }
                }

                var newTag = if (addPrefix) "[$profileName] $originalTag" else originalTag
                if (newTag in usedTags) {
                    var idx = 2
                    while ("$newTag ($idx)" in usedTags) idx++
                    newTag = "$newTag ($idx)"
                }
                usedTags.add(newTag)
                profileTagMap[originalTag] = newTag

                if (fp != null) {
                    seenFingerprints[fp] = newTag
                }

                profilePendingNodes.add(newTag to ob)
                keptNodeTags.add(newTag)
            }

            if (profileIdx == 0) {
                baseTagRenameMap.putAll(profileTagMap)
            }

            for ((newTag, ob) in profilePendingNodes) {
                val updatedMap = LinkedHashMap<String, JsonElement>(ob)
                updatedMap["tag"] = JsonPrimitive(newTag)
                val oldDetour = (ob["detour"] as? JsonPrimitive)?.contentOrNull
                if (!oldDetour.isNullOrBlank()) {
                    val remapped = profileTagMap[oldDetour]
                    if (remapped != null) {
                        updatedMap["detour"] = JsonPrimitive(remapped)
                    }
                }
                mergedOutbounds.add(JsonObject(updatedMap))
            }
        }

        // Rebuild base group outbounds (selector / urltest) with merged node tags
        if (existingGroups.isEmpty()) {
            val selectorMembers = if (keptNodeTags.isNotEmpty()) keptNodeTags else builtInTags.toList()
            if (selectorMembers.isNotEmpty()) {
                mergedOutbounds.add(
                    0,
                    JsonObject(
                        mapOf(
                            "type" to JsonPrimitive("selector"),
                            "tag" to JsonPrimitive("proxy"),
                            "outbounds" to JsonArray(selectorMembers.map { JsonPrimitive(it) }),
                        ),
                    ),
                )
            }
        } else {
            val rebuiltGroups = existingGroups.map { grp ->
                val grpMap = LinkedHashMap<String, JsonElement>(grp)
                val rawOldMembers = (grp["outbounds"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    ?: emptyList()
                val preservedNonNodeMembers = rawOldMembers.filter {
                    it in groupTags || it in builtInTags || it in endpointTags
                }
                val hadProxyNodes = rawOldMembers.any {
                    it !in groupTags && it !in builtInTags && it !in endpointTags
                }
                val newMembers = if (hadProxyNodes || preservedNonNodeMembers.isEmpty()) {
                    (preservedNonNodeMembers + keptNodeTags).distinct()
                } else {
                    preservedNonNodeMembers.distinct()
                }
                grpMap["outbounds"] = JsonArray(newMembers.map { JsonPrimitive(it) })
                val oldDefault = (grp["default"] as? JsonPrimitive)?.contentOrNull
                if (!oldDefault.isNullOrBlank()) {
                    val remappedDefault = baseTagRenameMap[oldDefault] ?: oldDefault
                    if (remappedDefault in newMembers) {
                        grpMap["default"] = JsonPrimitive(remappedDefault)
                    } else {
                        grpMap.remove("default")
                    }
                }
                JsonObject(grpMap)
            }
            mergedOutbounds.addAll(0, rebuiltGroups)
        }

        base["outbounds"] = JsonArray(mergedOutbounds)
        if (baseTagRenameMap.isNotEmpty()) {
            remapBaseReferences(base, baseTagRenameMap)
        }
        return YamlJsonCodec.prettyJson(JsonObject(base))
    }

    private fun remapOutboundRef(
        elem: JsonElement?,
        renameMap: Map<String, String>,
    ): JsonElement? {
        when (elem) {
            is JsonPrimitive -> {
                val oldTag = elem.contentOrNull ?: return null
                val newTag = renameMap[oldTag] ?: return null
                return if (newTag != oldTag) JsonPrimitive(newTag) else null
            }
            is JsonObject -> {
                val oldTag = (elem["tag"] as? JsonPrimitive)?.contentOrNull ?: return null
                val newTag = renameMap[oldTag] ?: return null
                if (newTag == oldTag) return null
                val updated = LinkedHashMap<String, JsonElement>(elem)
                updated["tag"] = JsonPrimitive(newTag)
                return JsonObject(updated)
            }
            else -> return null
        }
    }

    private fun remapRuleOutbounds(
        rules: JsonArray,
        renameMap: Map<String, String>,
    ): Pair<JsonArray, Boolean> {
        var changed = false
        val updated = rules.map { elem ->
            val obj = elem as? JsonObject ?: return@map elem
            var map: MutableMap<String, JsonElement>? = null
            val remappedOut = remapOutboundRef(obj["outbound"], renameMap)
            if (remappedOut != null) {
                map = LinkedHashMap(obj)
                map["outbound"] = remappedOut
            }
            // Logical / nested rules carry child rules under "rules".
            val childRules = obj["rules"] as? JsonArray
            if (childRules != null) {
                val (remappedChildren, childChanged) = remapRuleOutbounds(childRules, renameMap)
                if (childChanged) {
                    if (map == null) map = LinkedHashMap(obj)
                    map["rules"] = remappedChildren
                }
            }
            if (map != null) {
                changed = true
                JsonObject(map)
            } else {
                elem
            }
        }
        return JsonArray(updated) to changed
    }

    private fun remapBaseReferences(
        base: LinkedHashMap<String, JsonElement>,
        renameMap: Map<String, String>,
    ) {
        val routeElem = base["route"] as? JsonObject
        if (routeElem != null) {
            val routeMap = LinkedHashMap<String, JsonElement>(routeElem)
            var routeChanged = false
            val remappedFinal = remapOutboundRef(routeMap["final"], renameMap)
            if (remappedFinal != null) {
                routeMap["final"] = remappedFinal
                routeChanged = true
            }
            val rules = routeMap["rules"] as? JsonArray
            if (rules != null) {
                val (updatedRules, rulesChanged) = remapRuleOutbounds(rules, renameMap)
                if (rulesChanged) {
                    routeMap["rules"] = updatedRules
                    routeChanged = true
                }
            }
            val ruleSets = routeMap["rule_set"] as? JsonArray
            if (ruleSets != null) {
                var rsChanged = false
                val updatedRs = ruleSets.map { elem ->
                    val obj = elem as? JsonObject ?: return@map elem
                    val remappedDetour = remapOutboundRef(obj["download_detour"], renameMap)
                    if (remappedDetour != null) {
                        rsChanged = true
                        val map = LinkedHashMap<String, JsonElement>(obj)
                        map["download_detour"] = remappedDetour
                        JsonObject(map)
                    } else {
                        elem
                    }
                }
                if (rsChanged) {
                    routeMap["rule_set"] = JsonArray(updatedRs)
                    routeChanged = true
                }
            }
            if (routeChanged) {
                base["route"] = JsonObject(routeMap)
            }
        }
        val dnsElem = base["dns"] as? JsonObject
        if (dnsElem != null) {
            val servers = dnsElem["servers"] as? JsonArray
            if (servers != null) {
                var serversChanged = false
                val updatedServers = servers.map { elem ->
                    val obj = elem as? JsonObject ?: return@map elem
                    val remappedDetour = remapOutboundRef(obj["detour"], renameMap)
                    if (remappedDetour != null) {
                        serversChanged = true
                        val map = LinkedHashMap<String, JsonElement>(obj)
                        map["detour"] = remappedDetour
                        JsonObject(map)
                    } else {
                        elem
                    }
                }
                if (serversChanged) {
                    val dnsMap = LinkedHashMap<String, JsonElement>(dnsElem)
                    dnsMap["servers"] = JsonArray(updatedServers)
                    base["dns"] = JsonObject(dnsMap)
                }
            }
        }
    }

    private fun canonicalizeJson(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(element.toSortedMap().mapValues { canonicalizeJson(it.value) })
        is JsonArray -> JsonArray(element.map { canonicalizeJson(it) })
        else -> element
    }

    private fun fingerprint(outbound: JsonObject): String {
        val normalized = LinkedHashMap<String, JsonElement>(outbound)
        normalized.remove("tag")
        val canonical = canonicalizeJson(JsonObject(normalized)).toString()
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }
}
