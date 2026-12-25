package io.nekohasekai.sfa.override

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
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

        val baseBuiltInOutbounds = mutableListOf<JsonObject>()
        for (ob in baseOutbounds) {
            val type = (ob["type"] as? JsonPrimitive)?.contentOrNull ?: continue
            val tag = (ob["tag"] as? JsonPrimitive)?.contentOrNull ?: continue
            if (type in builtInTypes) {
                baseBuiltInOutbounds.add(ob)
                usedTags.add(tag)
                builtInTags.add(tag)
            }
        }

        // Collect proxy nodes from all profiles (two-pass per profile to rewrite detour references)
        val baseTagRenameMap = HashMap<String, String>()
        val collectedProxyOutbounds = mutableListOf<JsonObject>()
        val extraBuiltInOutbounds = mutableListOf<JsonObject>()
        for ((profileIdx, pair) in parsed.withIndex()) {
            val (profileName, obj) = pair
            val outbounds = (obj["outbounds"] as? JsonArray)
                ?.mapNotNull { it as? JsonObject } ?: continue
            val profileProxyByTag = HashMap<String, JsonObject>()
            val profileBuiltInByTag = HashMap<String, JsonObject>()
            val profileGroupTags = HashSet<String>()
            for (ob in outbounds) {
                val type = (ob["type"] as? JsonPrimitive)?.contentOrNull ?: continue
                val tag = (ob["tag"] as? JsonPrimitive)?.contentOrNull ?: continue
                when (type) {
                    in builtInTypes -> profileBuiltInByTag[tag] = ob
                    in groupTypes -> profileGroupTags.add(tag)
                    else -> profileProxyByTag[tag] = ob
                }
            }
            val profileTagMap = HashMap<String, String>()
            val profilePendingNodes = mutableListOf<Pair<String, JsonObject>>()

            for (ob in outbounds) {
                val type = (ob["type"] as? JsonPrimitive)?.contentOrNull ?: continue
                val originalTag = (ob["tag"] as? JsonPrimitive)?.contentOrNull ?: continue
                if (type in builtInTypes || type in groupTypes) continue

                val fp = if (deduplicate) fingerprint(ob, profileProxyByTag) else null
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
            } else {
                // Preserve any secondary profile custom built-in outbound (e.g. "direct-v4")
                // referenced via detour by a kept secondary proxy node so detour never dangles.
                for ((_, ob) in profilePendingNodes) {
                    val detourTag = extractOutboundRefTag(ob["detour"]) ?: continue
                    if (detourTag in profileTagMap || detourTag in builtInTags) continue
                    val secondaryBuiltIn = profileBuiltInByTag[detourTag] ?: continue
                    var mappedTag = detourTag
                    if (mappedTag in usedTags) {
                        var idx = 2
                        while ("$mappedTag ($idx)" in usedTags) idx++
                        mappedTag = "$mappedTag ($idx)"
                    }
                    usedTags.add(mappedTag)
                    builtInTags.add(mappedTag)
                    profileTagMap[detourTag] = mappedTag
                    val updatedBuiltIn = LinkedHashMap<String, JsonElement>(secondaryBuiltIn)
                    updatedBuiltIn["tag"] = JsonPrimitive(mappedTag)
                    val builtInDetour = extractOutboundRefTag(secondaryBuiltIn["detour"])
                    val remappedBuiltInDetour = remapOutboundRef(secondaryBuiltIn["detour"], profileTagMap)
                    if (remappedBuiltInDetour != null) {
                        updatedBuiltIn["detour"] = remappedBuiltInDetour
                    } else if (
                        builtInDetour != null &&
                        (
                            builtInDetour in profileGroupTags ||
                                (builtInDetour !in profileTagMap && builtInDetour !in builtInTags && builtInDetour !in endpointTags)
                            )
                    ) {
                        updatedBuiltIn.remove("detour")
                    }
                    extraBuiltInOutbounds.add(JsonObject(updatedBuiltIn))
                }
            }

            for ((newTag, ob) in profilePendingNodes) {
                val updatedMap = LinkedHashMap<String, JsonElement>(ob)
                updatedMap["tag"] = JsonPrimitive(newTag)
                val detourTag = extractOutboundRefTag(ob["detour"])
                val remappedDetour = remapOutboundRef(ob["detour"], profileTagMap)
                if (remappedDetour != null) {
                    updatedMap["detour"] = remappedDetour
                } else if (
                    profileIdx > 0 &&
                    detourTag != null &&
                    (
                        detourTag in profileGroupTags ||
                            (detourTag !in profileTagMap && detourTag !in builtInTags && detourTag !in endpointTags)
                        )
                ) {
                    // Secondary profile groups and endpoints are not merged into base; always drop
                    // detours to secondary groups (even if base shares the name, preventing cycles)
                    // or to any unmerged secondary tag.
                    updatedMap.remove("detour")
                }
                collectedProxyOutbounds.add(JsonObject(updatedMap))
            }
        }

        // Remap detours on base built-in outbounds in case they target a renamed base proxy node.
        for (ob in baseBuiltInOutbounds) {
            val remappedDetour = remapOutboundRef(ob["detour"], baseTagRenameMap)
            if (remappedDetour != null) {
                val updated = LinkedHashMap<String, JsonElement>(ob)
                updated["detour"] = remappedDetour
                mergedOutbounds.add(JsonObject(updated))
            } else {
                mergedOutbounds.add(ob)
            }
        }
        mergedOutbounds.addAll(extraBuiltInOutbounds)
        mergedOutbounds.addAll(collectedProxyOutbounds)

        // Rebuild base group outbounds (selector / urltest) with merged node tags
        val droppedGroupTags = HashSet<String>()
        if (existingGroups.isEmpty()) {
            val selectorMembers = if (keptNodeTags.isNotEmpty()) keptNodeTags else builtInTags.toList()
            if (selectorMembers.isNotEmpty()) {
                var selectorTag = "proxy"
                if (selectorTag in usedTags) {
                    var idx = 2
                    while ("$selectorTag ($idx)" in usedTags) idx++
                    selectorTag = "$selectorTag ($idx)"
                }
                usedTags.add(selectorTag)
                mergedOutbounds.add(
                    0,
                    JsonObject(
                        mapOf(
                            "type" to JsonPrimitive("selector"),
                            "tag" to JsonPrimitive(selectorTag),
                            "outbounds" to JsonArray(selectorMembers.map { JsonPrimitive(it) }),
                        ),
                    ),
                )
            }
        } else {
            val rebuiltGroups = existingGroups.mapNotNull { grp ->
                val grpMap = LinkedHashMap<String, JsonElement>(grp)
                val rawOldElems = (grp["outbounds"] as? JsonArray)?.toList() ?: emptyList()
                val preservedNonNodeElems = mutableListOf<JsonElement>()
                var hadProxyNodes = false
                for (elem in rawOldElems) {
                    val refTag = extractOutboundRefTag(elem) ?: continue
                    if (refTag in groupTags || refTag in builtInTags || refTag in endpointTags) {
                        preservedNonNodeElems.add(elem)
                    } else {
                        hadProxyNodes = true
                    }
                }
                val combinedElems = if (hadProxyNodes || preservedNonNodeElems.isEmpty()) {
                    preservedNonNodeElems + keptNodeTags.map { JsonPrimitive(it) }
                } else {
                    preservedNonNodeElems
                }
                val dedupedElems = dedupeOutboundRefs(combinedElems)
                val finalElems = if (dedupedElems.isEmpty()) {
                    builtInTags.map { JsonPrimitive(it) }
                } else {
                    dedupedElems
                }
                if (finalElems.isEmpty()) {
                    (grp["tag"] as? JsonPrimitive)?.contentOrNull?.let { droppedGroupTags.add(it) }
                    return@mapNotNull null
                }
                val memberTags = finalElems.mapNotNull(::extractOutboundRefTag).toSet()
                grpMap["outbounds"] = JsonArray(finalElems)
                val oldDefault = (grp["default"] as? JsonPrimitive)?.contentOrNull
                if (!oldDefault.isNullOrBlank()) {
                    val remappedDefault = baseTagRenameMap[oldDefault] ?: oldDefault
                    if (remappedDefault in memberTags) {
                        grpMap["default"] = JsonPrimitive(remappedDefault)
                    } else {
                        grpMap.remove("default")
                    }
                }
                JsonObject(grpMap)
            }
            val cleanedGroups = if (droppedGroupTags.isEmpty()) {
                rebuiltGroups
            } else {
                var current = rebuiltGroups
                while (true) {
                    val prevDroppedCount = droppedGroupTags.size
                    current = current.mapNotNull { grp ->
                        val grpMap = LinkedHashMap<String, JsonElement>(grp)
                        val filtered = ((grp["outbounds"] as? JsonArray) ?: emptyList()).filter { elem ->
                            val refTag = extractOutboundRefTag(elem)
                            refTag == null || refTag !in droppedGroupTags
                        }
                        if (filtered.isEmpty()) {
                            (grp["tag"] as? JsonPrimitive)?.contentOrNull?.let { droppedGroupTags.add(it) }
                            return@mapNotNull null
                        }
                        grpMap["outbounds"] = JsonArray(filtered)
                        val curDefault = (grpMap["default"] as? JsonPrimitive)?.contentOrNull
                        if (curDefault != null && curDefault in droppedGroupTags) {
                            grpMap.remove("default")
                        }
                        JsonObject(grpMap)
                    }
                    if (droppedGroupTags.size == prevDroppedCount) break
                }
                current
            }
            mergedOutbounds.addAll(0, cleanedGroups)
        }

        base["outbounds"] = JsonArray(mergedOutbounds)
        if (baseTagRenameMap.isNotEmpty()) {
            remapBaseReferences(base, baseTagRenameMap)
        }
        if (droppedGroupTags.isNotEmpty()) {
            val fallbackTag = mergedOutbounds.firstNotNullOfOrNull {
                (it["tag"] as? JsonPrimitive)?.contentOrNull
            }
            if (fallbackTag != null) {
                val droppedRemap = droppedGroupTags.associateWith { fallbackTag }
                val remappedOutbounds = mergedOutbounds.map { ob ->
                    val remappedDetour = remapOutboundRef(ob["detour"], droppedRemap)
                    if (remappedDetour != null) {
                        val updated = LinkedHashMap<String, JsonElement>(ob)
                        updated["detour"] = remappedDetour
                        JsonObject(updated)
                    } else {
                        ob
                    }
                }
                base["outbounds"] = JsonArray(remappedOutbounds)
                remapBaseReferences(base, droppedRemap)
            } else {
                cleanupDroppedGroupFinal(base, droppedGroupTags, null)
            }
        }
        return YamlJsonCodec.prettyJson(JsonObject(base))
    }

    private fun extractOutboundRefTag(elem: JsonElement?): String? = when (elem) {
        is JsonPrimitive -> elem.contentOrNull?.takeIf { it.isNotBlank() }
        is JsonObject -> (elem["tag"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        else -> null
    }

    private fun dedupeOutboundRefs(elements: List<JsonElement>): List<JsonElement> {
        val seen = HashSet<String>(elements.size)
        val result = ArrayList<JsonElement>(elements.size)
        for (elem in elements) {
            val key = canonicalizeJson(elem).toString()
            if (seen.add(key)) {
                result.add(elem)
            }
        }
        return result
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
                val (updatedServers, serversChanged) = remapDetourInArray(servers, renameMap)
                if (serversChanged) {
                    val dnsMap = LinkedHashMap<String, JsonElement>(dnsElem)
                    dnsMap["servers"] = updatedServers
                    base["dns"] = JsonObject(dnsMap)
                }
            }
        }
        val ntpElem = base["ntp"] as? JsonObject
        if (ntpElem != null) {
            val remappedDetour = remapOutboundRef(ntpElem["detour"], renameMap)
            if (remappedDetour != null) {
                val ntpMap = LinkedHashMap<String, JsonElement>(ntpElem)
                ntpMap["detour"] = remappedDetour
                base["ntp"] = JsonObject(ntpMap)
            }
        }
        val sectionNestedDialers = mapOf(
            "endpoints" to listOf("derp_dialer", "wireguard_dialer"),
            "http_clients" to emptyList(),
            "services" to listOf("control_dialer", "tunnel_dialer"),
        )
        for ((section, nestedKeys) in sectionNestedDialers) {
            val array = base[section] as? JsonArray ?: continue
            val (updated, changed) = remapDetourInArray(array, renameMap, nestedKeys)
            if (changed) {
                base[section] = updated
            }
        }
    }

    private fun cleanupDroppedGroupFinal(
        base: LinkedHashMap<String, JsonElement>,
        droppedGroupTags: Set<String>,
        fallbackTag: String?,
    ) {
        val routeElem = base["route"] as? JsonObject ?: return
        val finalTag = extractOutboundRefTag(routeElem["final"]) ?: return
        if (finalTag !in droppedGroupTags) return
        val routeMap = LinkedHashMap<String, JsonElement>(routeElem)
        if (fallbackTag != null) {
            routeMap["final"] = JsonPrimitive(fallbackTag)
        } else {
            routeMap.remove("final")
        }
        base["route"] = JsonObject(routeMap)
    }

    private fun remapDetourInArray(
        array: JsonArray,
        renameMap: Map<String, String>,
        nestedDialerKeys: List<String> = emptyList(),
    ): Pair<JsonArray, Boolean> {
        var changed = false
        val updated = array.map { elem ->
            val obj = elem as? JsonObject ?: return@map elem
            var map: MutableMap<String, JsonElement>? = null
            val remappedDetour = remapOutboundRef(obj["detour"], renameMap)
            if (remappedDetour != null) {
                map = LinkedHashMap(obj)
                map["detour"] = remappedDetour
            }
            for (nestedKey in nestedDialerKeys) {
                val nestedObj = (map?.get(nestedKey) ?: obj[nestedKey]) as? JsonObject ?: continue
                val remappedNested = remapOutboundRef(nestedObj["detour"], renameMap)
                if (remappedNested != null) {
                    if (map == null) map = LinkedHashMap(obj)
                    val updatedNested = LinkedHashMap<String, JsonElement>(nestedObj)
                    updatedNested["detour"] = remappedNested
                    map[nestedKey] = JsonObject(updatedNested)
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

    private fun canonicalizeJson(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(element.toSortedMap().mapValues { canonicalizeJson(it.value) })
        is JsonArray -> JsonArray(element.map { canonicalizeJson(it) })
        else -> element
    }

    private fun fingerprint(
        outbound: JsonObject,
        profileProxyByTag: Map<String, JsonObject> = emptyMap(),
        visited: Set<String> = emptySet(),
    ): String {
        val normalized = LinkedHashMap<String, JsonElement>(outbound)
        normalized.remove("tag")
        val detourElem = normalized["detour"]
        val detourTag = extractOutboundRefTag(detourElem)
        if (detourTag != null && detourTag !in visited) {
            val upstream = profileProxyByTag[detourTag]
            if (upstream != null) {
                val upstreamFp = fingerprint(upstream, profileProxyByTag, visited + detourTag)
                normalized["detour"] = when (detourElem) {
                    is JsonObject -> {
                        val updated = LinkedHashMap<String, JsonElement>(detourElem)
                        updated["tag"] = JsonPrimitive("__detour_fp__:$upstreamFp")
                        JsonObject(updated)
                    }
                    else -> JsonPrimitive("__detour_fp__:$upstreamFp")
                }
            }
        }
        val canonical = canonicalizeJson(JsonObject(normalized)).toString()
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }
}
