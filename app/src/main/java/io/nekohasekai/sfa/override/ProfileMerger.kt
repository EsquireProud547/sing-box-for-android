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
        val baseBuiltInTags = HashSet<String>()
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
                baseBuiltInTags.add(tag)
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
            val profileEndpointTags = if (profileIdx > 0) {
                (
                    (obj["endpoints"] as? JsonArray)
                        ?.mapNotNull { ((it as? JsonObject)?.get("tag") as? JsonPrimitive)?.contentOrNull }
                        ?.toSet()
                    ).orEmpty()
            } else {
                emptySet()
            }
            val unmergedSecondaryTargets = if (profileIdx > 0) profileGroupTags + profileEndpointTags else emptySet()
            val profileTagMap = HashMap<String, String>()
            val profilePendingNodes = mutableListOf<Pair<String, JsonObject>>()

            for (ob in outbounds) {
                val type = (ob["type"] as? JsonPrimitive)?.contentOrNull ?: continue
                val originalTag = (ob["tag"] as? JsonPrimitive)?.contentOrNull ?: continue
                if (type in builtInTypes || type in groupTypes) continue

                val fp = if (deduplicate) {
                    fingerprint(
                        ob,
                        profileProxyByTag,
                        profileBuiltInByTag,
                        ignoredDetourTags = unmergedSecondaryTargets,
                    )
                } else {
                    null
                }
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
                // Phase 1: BFS over reachable secondary built-ins to collect the full transitive closure
                // before deduplicating, so chained built-ins (A -> B) compare against final mapped tags.
                val pendingRefs = ArrayDeque<JsonObject>(profilePendingNodes.size)
                for ((_, ob) in profilePendingNodes) {
                    pendingRefs.addLast(ob)
                }
                val reachableBuiltInTags = mutableListOf<String>()
                val visitedBuiltIns = HashSet<String>()
                while (pendingRefs.isNotEmpty()) {
                    val ob = pendingRefs.removeFirst()
                    val referencedTags = listOfNotNull(
                        extractOutboundRefTag(ob["detour"]),
                        extractOutboundRefTag((ob["http_client"] as? JsonObject)?.get("detour")),
                        extractOutboundRefTag(((ob["realm"] as? JsonObject)?.get("http_client") as? JsonObject)?.get("detour")),
                    )
                    for (detourTag in referencedTags) {
                        if (detourTag in profileTagMap || !visitedBuiltIns.add(detourTag)) continue
                        val secondaryBuiltIn = profileBuiltInByTag[detourTag] ?: continue
                        reachableBuiltInTags.add(detourTag)
                        pendingRefs.addLast(secondaryBuiltIn)
                    }
                }
                // Phase 2: Post-order DFS guarantees every dependency (leaf) is resolved and added
                // to profileTagMap before any dependent built-in compares canonical configs for dedup,
                // even when a leaf is also referenced directly by a proxy node.
                val orderedBuiltInTags = mutableListOf<String>()
                val dfsVisited = HashSet<String>()
                fun visitBuiltIn(tag: String) {
                    if (!dfsVisited.add(tag)) return
                    val ob = profileBuiltInByTag[tag] ?: return
                    val deps = listOfNotNull(
                        extractOutboundRefTag(ob["detour"]),
                        extractOutboundRefTag((ob["http_client"] as? JsonObject)?.get("detour")),
                        extractOutboundRefTag(((ob["realm"] as? JsonObject)?.get("http_client") as? JsonObject)?.get("detour")),
                    )
                    for (dep in deps) {
                        if (dep in visitedBuiltIns) {
                            visitBuiltIn(dep)
                        }
                    }
                    orderedBuiltInTags.add(tag)
                }
                for (tag in reachableBuiltInTags) {
                    visitBuiltIn(tag)
                }
                val copiedBuiltIns = mutableListOf<Pair<JsonObject, LinkedHashMap<String, JsonElement>>>()
                for (detourTag in orderedBuiltInTags) {
                    val secondaryBuiltIn = profileBuiltInByTag[detourTag] ?: continue
                    if (detourTag in builtInTags) {
                        val existingBuiltIn = (baseBuiltInOutbounds + extraBuiltInOutbounds)
                            .firstOrNull { (it["tag"] as? JsonPrimitive)?.contentOrNull == detourTag }
                        val (remappedSecondary, _) = remapDetourInObject(secondaryBuiltIn, profileTagMap, listOf("http_client"))
                        if (existingBuiltIn != null &&
                            canonicalWithoutTag(existingBuiltIn) == canonicalWithoutTag(remappedSecondary)
                        ) {
                            profileTagMap[detourTag] = detourTag
                            continue
                        }
                    }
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
                    copiedBuiltIns.add(secondaryBuiltIn to updatedBuiltIn)
                }
                // Remap built-in detours after the full transitive closure populates profileTagMap.
                for ((secondaryBuiltIn, updatedBuiltIn) in copiedBuiltIns) {
                    val builtInTag = (updatedBuiltIn["tag"] as? JsonPrimitive)?.contentOrNull
                    val (remappedObj, _) = remapDetourInObject(
                        JsonObject(updatedBuiltIn),
                        profileTagMap,
                        listOf("http_client"),
                        selfTag = builtInTag,
                    )
                    val finalBuiltIn = LinkedHashMap<String, JsonElement>(remappedObj)
                    val builtInDetour = extractOutboundRefTag(secondaryBuiltIn["detour"])
                    if (
                        remapOutboundRef(secondaryBuiltIn["detour"], profileTagMap) == null &&
                        builtInDetour != null &&
                        (
                            builtInDetour in unmergedSecondaryTargets ||
                                (builtInDetour !in profileTagMap && builtInDetour !in builtInTags && builtInDetour !in endpointTags)
                            )
                    ) {
                        finalBuiltIn.remove("detour")
                    }
                    extraBuiltInOutbounds.add(JsonObject(finalBuiltIn))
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
                        detourTag in unmergedSecondaryTargets ||
                            (detourTag !in profileTagMap && detourTag !in builtInTags && detourTag !in endpointTags)
                        )
                ) {
                    // Secondary profile groups and endpoints are not merged into base; always drop
                    // detours to secondary groups/endpoints (even if base shares the name, preventing
                    // cycles or misrouting through an unrelated base endpoint) or any unmerged tag.
                    updatedMap.remove("detour")
                }
                val httpClientObj = ob["http_client"] as? JsonObject
                if (httpClientObj != null) {
                    val hcDetourTag = extractOutboundRefTag(httpClientObj["detour"])
                    val remappedHcDetour = remapOutboundRef(httpClientObj["detour"], profileTagMap)
                    if (remappedHcDetour != null) {
                        val hcMap = LinkedHashMap<String, JsonElement>(httpClientObj)
                        hcMap["detour"] = remappedHcDetour
                        updatedMap["http_client"] = JsonObject(hcMap)
                    } else if (
                        profileIdx > 0 &&
                        hcDetourTag != null &&
                        (
                            hcDetourTag in unmergedSecondaryTargets ||
                                (hcDetourTag !in profileTagMap && hcDetourTag !in builtInTags && hcDetourTag !in endpointTags)
                            )
                    ) {
                        val hcMap = LinkedHashMap<String, JsonElement>(httpClientObj)
                        hcMap.remove("detour")
                        updatedMap["http_client"] = JsonObject(hcMap)
                    }
                }
                // Hysteria2 outbound realm.http_client embeds DialerOptions.detour (option/hysteria2.go).
                val realmObj = ob["realm"] as? JsonObject
                val realmHcObj = realmObj?.get("http_client") as? JsonObject
                if (realmObj != null && realmHcObj != null) {
                    val realmDetourTag = extractOutboundRefTag(realmHcObj["detour"])
                    val remappedRealmDetour = remapOutboundRef(realmHcObj["detour"], profileTagMap)
                    if (remappedRealmDetour != null) {
                        val hcMap = LinkedHashMap<String, JsonElement>(realmHcObj)
                        hcMap["detour"] = remappedRealmDetour
                        val realmMap = LinkedHashMap<String, JsonElement>(realmObj)
                        realmMap["http_client"] = JsonObject(hcMap)
                        updatedMap["realm"] = JsonObject(realmMap)
                    } else if (
                        profileIdx > 0 &&
                        realmDetourTag != null &&
                        (
                            realmDetourTag in unmergedSecondaryTargets ||
                                (realmDetourTag !in profileTagMap && realmDetourTag !in builtInTags && realmDetourTag !in endpointTags)
                            )
                    ) {
                        val hcMap = LinkedHashMap<String, JsonElement>(realmHcObj)
                        hcMap.remove("detour")
                        val realmMap = LinkedHashMap<String, JsonElement>(realmObj)
                        realmMap["http_client"] = JsonObject(hcMap)
                        updatedMap["realm"] = JsonObject(realmMap)
                    }
                }
                collectedProxyOutbounds.add(JsonObject(updatedMap))
            }

            if (profileIdx == 0) {
                // Remap detours on base built-in outbounds immediately so secondary-profile
                // deduplication compares against the final remapped base built-ins.
                for (i in baseBuiltInOutbounds.indices) {
                    val (updated, _) = remapDetourInObject(baseBuiltInOutbounds[i], baseTagRenameMap, listOf("http_client"))
                    baseBuiltInOutbounds[i] = updated
                }
            }
        }

        mergedOutbounds.addAll(baseBuiltInOutbounds)
        mergedOutbounds.addAll(extraBuiltInOutbounds)
        mergedOutbounds.addAll(collectedProxyOutbounds)

        // Exclude "block" outbounds when falling back an empty group/selector to built-ins so
        // traffic is never silently blackholed.
        val nonBlockBuiltInTags = (baseBuiltInOutbounds + extraBuiltInOutbounds)
            .filter { ((it["type"] as? JsonPrimitive)?.contentOrNull) != "block" }
            .mapNotNull { (it["tag"] as? JsonPrimitive)?.contentOrNull }
            .distinct()

        // Rebuild base group outbounds (selector / urltest) with merged node tags
        val droppedGroupTags = HashSet<String>()
        if (existingGroups.isEmpty()) {
            val selectorMembers = if (keptNodeTags.isNotEmpty()) keptNodeTags else nonBlockBuiltInTags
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
                    if (refTag in groupTags || refTag in baseBuiltInTags || refTag in endpointTags) {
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
                    nonBlockBuiltInTags.map { JsonPrimitive(it) }
                } else {
                    dedupedElems
                }
                if (finalElems.isEmpty()) {
                    (grp["tag"] as? JsonPrimitive)?.contentOrNull?.let { droppedGroupTags.add(it) }
                    return@mapNotNull null
                }
                val memberTags = finalElems.mapNotNull(::extractOutboundRefTag).toSet()
                grpMap["outbounds"] = JsonArray(finalElems)
                val defaultElem = grp["default"]
                val oldDefaultTag = extractOutboundRefTag(defaultElem)
                if (oldDefaultTag != null) {
                    val remappedDefaultTag = baseTagRenameMap[oldDefaultTag] ?: oldDefaultTag
                    if (remappedDefaultTag in memberTags) {
                        grpMap["default"] = remapOutboundRef(defaultElem, baseTagRenameMap) ?: defaultElem!!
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
                        val curDefaultTag = extractOutboundRefTag(grpMap["default"])
                        if (curDefaultTag != null && curDefaultTag in droppedGroupTags) {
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
            // Prefer a non-block outbound (group > proxy > direct > any) as fallback so traffic
            // is never silently blackholed by a "block" outbound.
            val fallbackTag = mergedOutbounds
                .firstOrNull { ((it["type"] as? JsonPrimitive)?.contentOrNull) != "block" && (it["tag"] as? JsonPrimitive)?.contentOrNull != null }
                ?.let { (it["tag"] as? JsonPrimitive)?.contentOrNull }
                ?: mergedOutbounds.firstNotNullOfOrNull { (it["tag"] as? JsonPrimitive)?.contentOrNull }
            // For outbound.detour remapping, never fall back to a selector/urltest group because
            // remapping a member's detour to a surviving group that contains it creates a 2-hop cycle.
            val outboundDetourFallbackTag = mergedOutbounds
                .firstOrNull {
                    val type = (it["type"] as? JsonPrimitive)?.contentOrNull
                    type == "direct" && (it["tag"] as? JsonPrimitive)?.contentOrNull != null
                }?.let { (it["tag"] as? JsonPrimitive)?.contentOrNull }
                ?: mergedOutbounds.firstOrNull {
                    val type = (it["type"] as? JsonPrimitive)?.contentOrNull
                    type != "block" && type !in groupTypes && (it["tag"] as? JsonPrimitive)?.contentOrNull != null
                }?.let { (it["tag"] as? JsonPrimitive)?.contentOrNull }
            if (fallbackTag != null) {
                val droppedRemap = droppedGroupTags.associateWith { fallbackTag }
                val remappedOutbounds = mergedOutbounds.map { ob ->
                    val obTag = (ob["tag"] as? JsonPrimitive)?.contentOrNull
                    if (outboundDetourFallbackTag != null) {
                        val detourRemap = droppedGroupTags.associateWith { outboundDetourFallbackTag }
                        val (updatedOb, _) = remapDetourInObject(ob, detourRemap, listOf("http_client"), selfTag = obTag)
                        remapRealmHttpClientDetour(updatedOb, detourRemap, selfTag = obTag).first
                    } else {
                        val (cleanedOb, _) = cleanupDroppedDetourInObject(ob, droppedGroupTags, listOf("http_client"))
                        cleanupDroppedRealmHttpClientDetour(cleanedOb, droppedGroupTags).first
                    }
                }
                base["outbounds"] = JsonArray(remappedOutbounds)
                remapBaseReferences(base, droppedRemap)
            } else {
                cleanupDroppedGroupReferences(base, droppedGroupTags)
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
                    var map: LinkedHashMap<String, JsonElement>? = null
                    val remappedDetour = remapOutboundRef(obj["download_detour"], renameMap)
                    if (remappedDetour != null) {
                        map = LinkedHashMap(obj)
                        map["download_detour"] = remappedDetour
                    }
                    val httpClient = (map ?: obj)["http_client"] as? JsonObject
                    if (httpClient != null) {
                        val (updatedHc, hcChanged) = remapDetourInObject(httpClient, renameMap)
                        if (hcChanged) {
                            if (map == null) map = LinkedHashMap(obj)
                            map["http_client"] = updatedHc
                        }
                    }
                    if (map != null) {
                        rsChanged = true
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
            for (geoKey in listOf("geoip", "geosite")) {
                val geoObj = routeMap[geoKey] as? JsonObject ?: continue
                val remappedGeoDetour = remapOutboundRef(geoObj["download_detour"], renameMap)
                if (remappedGeoDetour != null) {
                    val geoMap = LinkedHashMap<String, JsonElement>(geoObj)
                    geoMap["download_detour"] = remappedGeoDetour
                    routeMap[geoKey] = JsonObject(geoMap)
                    routeChanged = true
                }
            }
            if (routeChanged) {
                base["route"] = JsonObject(routeMap)
            }
        }
        val expElem = base["experimental"] as? JsonObject
        if (expElem != null) {
            var expMap: LinkedHashMap<String, JsonElement>? = null
            val clashApi = expElem["clash_api"] as? JsonObject
            if (clashApi != null) {
                val remappedUiDetour = remapOutboundRef(clashApi["external_ui_download_detour"], renameMap)
                if (remappedUiDetour != null) {
                    val clashMap = LinkedHashMap<String, JsonElement>(clashApi)
                    clashMap["external_ui_download_detour"] = remappedUiDetour
                    expMap = LinkedHashMap(expElem)
                    expMap["clash_api"] = JsonObject(clashMap)
                }
            }
            val v2rayApi = (expMap?.get("v2ray_api") ?: expElem["v2ray_api"]) as? JsonObject
            val stats = v2rayApi?.get("stats") as? JsonObject
            val statsOutbounds = stats?.get("outbounds") as? JsonArray
            if (v2rayApi != null && stats != null && statsOutbounds != null) {
                var statsChanged = false
                val updatedStatsOutbounds = statsOutbounds.map { elem ->
                    val remapped = remapOutboundRef(elem, renameMap)
                    if (remapped != null) {
                        statsChanged = true
                        remapped
                    } else {
                        elem
                    }
                }
                if (statsChanged) {
                    val statsMap = LinkedHashMap<String, JsonElement>(stats)
                    statsMap["outbounds"] = JsonArray(updatedStatsOutbounds)
                    val v2rayMap = LinkedHashMap<String, JsonElement>(v2rayApi)
                    v2rayMap["stats"] = JsonObject(statsMap)
                    if (expMap == null) expMap = LinkedHashMap(expElem)
                    expMap["v2ray_api"] = JsonObject(v2rayMap)
                }
            }
            if (expMap != null) {
                base["experimental"] = JsonObject(expMap)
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
        val inboundsArray = base["inbounds"] as? JsonArray
        if (inboundsArray != null) {
            val (updatedInbounds, inbChanged) = remapInboundDetours(inboundsArray, renameMap)
            if (inbChanged) {
                base["inbounds"] = updatedInbounds
            }
        }
        val sectionNestedDialers = mapOf(
            "endpoints" to listOf("derp_dialer", "wireguard_dialer", "relay_dialer"),
            "http_clients" to emptyList(),
            "certificate_providers" to listOf("http_client"),
        )
        for ((section, nestedKeys) in sectionNestedDialers) {
            val array = base[section] as? JsonArray ?: continue
            val (updated, changed) = remapDetourInArray(array, renameMap, nestedKeys)
            if (changed) {
                base[section] = updated
            }
        }
        // MASQUE/SSTP server endpoints embed InboundTLSOptionsContainer; IKEv2 server endpoints
        // embed top-level certificate_provider (with http_client.detour).
        val endpointsArray = base["endpoints"] as? JsonArray
        if (endpointsArray != null) {
            var epChanged = false
            val updatedEndpoints = endpointsArray.map { elem ->
                val obj = elem as? JsonObject ?: return@map elem
                var map: LinkedHashMap<String, JsonElement>? = null
                val tlsObj = obj["tls"] as? JsonObject
                if (tlsObj != null) {
                    val (remappedTls, tlsChanged) = remapInboundTlsDetours(tlsObj, renameMap)
                    if (tlsChanged) {
                        map = LinkedHashMap(obj)
                        map["tls"] = remappedTls
                    }
                }
                val certProviderObj = (map ?: obj)["certificate_provider"] as? JsonObject
                if (certProviderObj != null) {
                    val (remappedCp, cpChanged) = remapDetourInObject(certProviderObj, renameMap, listOf("http_client"))
                    if (cpChanged) {
                        if (map == null) map = LinkedHashMap(obj)
                        map["certificate_provider"] = remappedCp
                    }
                }
                if (map != null) {
                    epChanged = true
                    JsonObject(map)
                } else {
                    elem
                }
            }
            if (epChanged) {
                base["endpoints"] = JsonArray(updatedEndpoints)
            }
        }
        val servicesArray = base["services"] as? JsonArray
        if (servicesArray != null) {
            var svcChanged = false
            val updatedServices = servicesArray.map { elem ->
                val obj = elem as? JsonObject ?: return@map elem
                var map: LinkedHashMap<String, JsonElement>? = null
                // Only usbip-client embeds DialerOptions.detour (outbound ref); other services
                // embed ListenOptions.detour which references an inbound tag and must not be remapped.
                val svcType = (obj["type"] as? JsonPrimitive)?.contentOrNull
                if (svcType == "usbip-client") {
                    val remappedTop = remapOutboundRef(obj["detour"], renameMap)
                    if (remappedTop != null) {
                        map = LinkedHashMap(obj)
                        map["detour"] = remappedTop
                    }
                }
                for (nestedKey in listOf("control_dialer", "tunnel_dialer")) {
                    val nestedObj = (map ?: obj)[nestedKey] as? JsonObject ?: continue
                    val (updatedNested, nestedChanged) = remapDetourInObject(nestedObj, renameMap)
                    if (nestedChanged) {
                        if (map == null) map = LinkedHashMap(obj)
                        map[nestedKey] = updatedNested
                    }
                }
                val meshWith = (map ?: obj)["mesh_with"]
                when (meshWith) {
                    is JsonArray -> {
                        val (updatedMesh, meshChanged) = remapDetourInArray(meshWith, renameMap)
                        if (meshChanged) {
                            if (map == null) map = LinkedHashMap(obj)
                            map["mesh_with"] = updatedMesh
                        }
                    }
                    is JsonObject -> {
                        val (updatedMesh, meshChanged) = remapDetourInObject(meshWith, renameMap)
                        if (meshChanged) {
                            if (map == null) map = LinkedHashMap(obj)
                            map["mesh_with"] = updatedMesh
                        }
                    }
                    else -> {}
                }
                val verifyUrls = (map ?: obj)["verify_client_url"]
                when (verifyUrls) {
                    is JsonArray -> {
                        val (updatedUrls, urlsChanged) = remapDetourInArray(verifyUrls, renameMap)
                        if (urlsChanged) {
                            if (map == null) map = LinkedHashMap(obj)
                            map["verify_client_url"] = updatedUrls
                        }
                    }
                    is JsonObject -> {
                        val (updatedUrl, urlChanged) = remapDetourInObject(verifyUrls, renameMap)
                        if (urlChanged) {
                            if (map == null) map = LinkedHashMap(obj)
                            map["verify_client_url"] = updatedUrl
                        }
                    }
                    else -> {}
                }
                val dashboardObj = (map ?: obj)["dashboard"] as? JsonObject
                val dashboardHc = dashboardObj?.get("http_client") as? JsonObject
                if (dashboardObj != null && dashboardHc != null) {
                    val (updatedHc, hcChanged) = remapDetourInObject(dashboardHc, renameMap)
                    if (hcChanged) {
                        if (map == null) map = LinkedHashMap(obj)
                        val dashboardMap = LinkedHashMap<String, JsonElement>(dashboardObj)
                        dashboardMap["http_client"] = updatedHc
                        map["dashboard"] = JsonObject(dashboardMap)
                    }
                }
                val tlsObj = (map ?: obj)["tls"] as? JsonObject
                if (tlsObj != null) {
                    val (updatedTls, tlsChanged) = remapInboundTlsDetours(tlsObj, renameMap)
                    if (tlsChanged) {
                        if (map == null) map = LinkedHashMap(obj)
                        map["tls"] = updatedTls
                    }
                }
                if (map != null) {
                    svcChanged = true
                    JsonObject(map)
                } else {
                    elem
                }
            }
            if (svcChanged) {
                base["services"] = JsonArray(updatedServices)
            }
        }
    }

    private fun remapInboundDetours(
        inbounds: JsonArray,
        renameMap: Map<String, String>,
    ): Pair<JsonArray, Boolean> {
        var changed = false
        val updated = inbounds.map { elem ->
            val obj = elem as? JsonObject ?: return@map elem
            var map: LinkedHashMap<String, JsonElement>? = null
            // Note: ListenOptions.detour references another inbound tag, NOT an outbound; only
            // TailcatInboundOptions embeds DialerOptions.detour at the top level.
            if ((obj["type"] as? JsonPrimitive)?.contentOrNull == "tailcat") {
                val remappedTop = remapOutboundRef(obj["detour"], renameMap)
                if (remappedTop != null) {
                    map = LinkedHashMap(obj)
                    map["detour"] = remappedTop
                }
            }
            for (nestedKey in listOf("control_dialer", "tunnel_dialer", "http_client", "handshake")) {
                val nestedObj = (map ?: obj)[nestedKey] as? JsonObject ?: continue
                val (updatedNested, nestedChanged) = remapDetourInObject(nestedObj, renameMap)
                if (nestedChanged) {
                    if (map == null) map = LinkedHashMap(obj)
                    map[nestedKey] = updatedNested
                }
            }
            val realmObj = (map ?: obj)["realm"] as? JsonObject
            val realmHc = realmObj?.get("http_client") as? JsonObject
            if (realmObj != null && realmHc != null) {
                val (updatedHc, hcChanged) = remapDetourInObject(realmHc, renameMap)
                if (hcChanged) {
                    if (map == null) map = LinkedHashMap(obj)
                    val realmMap = LinkedHashMap<String, JsonElement>(realmObj)
                    realmMap["http_client"] = updatedHc
                    map["realm"] = JsonObject(realmMap)
                }
            }
            val tlsObj = (map ?: obj)["tls"] as? JsonObject
            if (tlsObj != null) {
                val (updatedTls, tlsChanged) = remapInboundTlsDetours(tlsObj, renameMap)
                if (tlsChanged) {
                    if (map == null) map = LinkedHashMap(obj)
                    map["tls"] = updatedTls
                }
            }
            val handshakeBySni = (map ?: obj)["handshake_for_server_name"] as? JsonObject
            if (handshakeBySni != null) {
                var sniChanged = false
                val sniMap = LinkedHashMap<String, JsonElement>(handshakeBySni)
                for ((sni, hsElem) in handshakeBySni) {
                    val hsObj = hsElem as? JsonObject ?: continue
                    val (updatedHs, hsChanged) = remapDetourInObject(hsObj, renameMap)
                    if (hsChanged) {
                        sniMap[sni] = updatedHs
                        sniChanged = true
                    }
                }
                if (sniChanged) {
                    if (map == null) map = LinkedHashMap(obj)
                    map["handshake_for_server_name"] = JsonObject(sniMap)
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

    private fun remapInboundTlsDetours(
        tlsObj: JsonObject,
        renameMap: Map<String, String>,
    ): Pair<JsonObject, Boolean> {
        var tlsMap: LinkedHashMap<String, JsonElement>? = null
        val acmeObj = tlsObj["acme"] as? JsonObject
        if (acmeObj != null) {
            val (updatedAcme, acmeChanged) = remapDetourInObject(acmeObj, renameMap, listOf("http_client"))
            if (acmeChanged) {
                tlsMap = LinkedHashMap(tlsObj)
                tlsMap["acme"] = updatedAcme
            }
        }
        val certProviderObj = (tlsMap ?: tlsObj)["certificate_provider"] as? JsonObject
        if (certProviderObj != null) {
            val (updatedProvider, providerChanged) = remapDetourInObject(certProviderObj, renameMap, listOf("http_client"))
            if (providerChanged) {
                if (tlsMap == null) tlsMap = LinkedHashMap(tlsObj)
                tlsMap["certificate_provider"] = updatedProvider
            }
        }
        val realityObj = (tlsMap ?: tlsObj)["reality"] as? JsonObject
        val realityHandshake = realityObj?.get("handshake") as? JsonObject
        if (realityObj != null && realityHandshake != null) {
            val (updatedHs, hsChanged) = remapDetourInObject(realityHandshake, renameMap)
            if (hsChanged) {
                if (tlsMap == null) tlsMap = LinkedHashMap(tlsObj)
                val realityMap = LinkedHashMap<String, JsonElement>(realityObj)
                realityMap["handshake"] = updatedHs
                tlsMap["reality"] = JsonObject(realityMap)
            }
        }
        return if (tlsMap != null) JsonObject(tlsMap) to true else tlsObj to false
    }

    private fun remapRealmHttpClientDetour(
        obj: JsonObject,
        renameMap: Map<String, String>,
        selfTag: String? = null,
    ): Pair<JsonObject, Boolean> {
        val realmObj = obj["realm"] as? JsonObject ?: return obj to false
        val realmHc = realmObj["http_client"] as? JsonObject ?: return obj to false
        val (updatedHc, hcChanged) = remapDetourInObject(realmHc, renameMap, selfTag = selfTag)
        if (!hcChanged) return obj to false
        val realmMap = LinkedHashMap<String, JsonElement>(realmObj)
        realmMap["http_client"] = updatedHc
        val map = LinkedHashMap<String, JsonElement>(obj)
        map["realm"] = JsonObject(realmMap)
        return JsonObject(map) to true
    }

    private fun cleanupDroppedRealmHttpClientDetour(
        obj: JsonObject,
        droppedGroupTags: Set<String>,
    ): Pair<JsonObject, Boolean> {
        val realmObj = obj["realm"] as? JsonObject ?: return obj to false
        val realmHc = realmObj["http_client"] as? JsonObject ?: return obj to false
        val (cleanedHc, hcChanged) = cleanupDroppedDetourInObject(realmHc, droppedGroupTags)
        if (!hcChanged) return obj to false
        val realmMap = LinkedHashMap<String, JsonElement>(realmObj)
        realmMap["http_client"] = cleanedHc
        val map = LinkedHashMap<String, JsonElement>(obj)
        map["realm"] = JsonObject(realmMap)
        return JsonObject(map) to true
    }

    private fun remapDetourInObject(
        obj: JsonObject,
        renameMap: Map<String, String>,
        nestedDialerKeys: List<String> = emptyList(),
        selfTag: String? = null,
    ): Pair<JsonObject, Boolean> {
        var map: LinkedHashMap<String, JsonElement>? = null
        val remappedDetour = remapOutboundRef(obj["detour"], renameMap)
        if (remappedDetour != null) {
            map = LinkedHashMap(obj)
            if (selfTag != null && extractOutboundRefTag(remappedDetour) == selfTag) {
                map.remove("detour")
            } else {
                map["detour"] = remappedDetour
            }
        }
        for (nestedKey in nestedDialerKeys) {
            val nestedObj = (map?.get(nestedKey) ?: obj[nestedKey]) as? JsonObject ?: continue
            val (updatedNested, nestedChanged) = remapDetourInObject(nestedObj, renameMap, selfTag = selfTag)
            if (nestedChanged) {
                if (map == null) map = LinkedHashMap(obj)
                map[nestedKey] = updatedNested
            }
        }
        return if (map != null) JsonObject(map) to true else obj to false
    }

    private fun cleanupDroppedGroupReferences(
        base: LinkedHashMap<String, JsonElement>,
        droppedGroupTags: Set<String>,
    ) {
        val routeElem = base["route"] as? JsonObject
        if (routeElem != null) {
            val routeMap = LinkedHashMap<String, JsonElement>(routeElem)
            var routeChanged = false
            val finalTag = extractOutboundRefTag(routeMap["final"])
            if (finalTag != null && finalTag in droppedGroupTags) {
                routeMap.remove("final")
                routeChanged = true
            }
            val rules = routeMap["rules"] as? JsonArray
            if (rules != null) {
                val (cleanedRules, rulesChanged) = removeDroppedGroupRules(rules, droppedGroupTags)
                if (rulesChanged) {
                    routeMap["rules"] = cleanedRules
                    routeChanged = true
                }
            }
            val ruleSets = routeMap["rule_set"] as? JsonArray
            if (ruleSets != null) {
                var rsChanged = false
                val cleanedRs = ruleSets.map { elem ->
                    val obj = elem as? JsonObject ?: return@map elem
                    var map: LinkedHashMap<String, JsonElement>? = null
                    val detour = extractOutboundRefTag(obj["download_detour"])
                    if (detour != null && detour in droppedGroupTags) {
                        map = LinkedHashMap(obj)
                        map.remove("download_detour")
                    }
                    val hc = (map ?: obj)["http_client"] as? JsonObject
                    val hcDetour = extractOutboundRefTag(hc?.get("detour"))
                    if (hc != null && hcDetour != null && hcDetour in droppedGroupTags) {
                        val hcMap = LinkedHashMap<String, JsonElement>(hc)
                        hcMap.remove("detour")
                        if (map == null) map = LinkedHashMap(obj)
                        map["http_client"] = JsonObject(hcMap)
                    }
                    if (map != null) {
                        rsChanged = true
                        JsonObject(map)
                    } else {
                        elem
                    }
                }
                if (rsChanged) {
                    routeMap["rule_set"] = JsonArray(cleanedRs)
                    routeChanged = true
                }
            }
            for (geoKey in listOf("geoip", "geosite")) {
                val geoObj = routeMap[geoKey] as? JsonObject ?: continue
                val detour = extractOutboundRefTag(geoObj["download_detour"])
                if (detour != null && detour in droppedGroupTags) {
                    val geoMap = LinkedHashMap<String, JsonElement>(geoObj)
                    geoMap.remove("download_detour")
                    routeMap[geoKey] = JsonObject(geoMap)
                    routeChanged = true
                }
            }
            if (routeChanged) {
                base["route"] = JsonObject(routeMap)
            }
        }
        val dnsElem = base["dns"] as? JsonObject
        val dnsServers = dnsElem?.get("servers") as? JsonArray
        if (dnsElem != null && dnsServers != null) {
            var dnsChanged = false
            val cleanedServers = dnsServers.map { elem ->
                val obj = elem as? JsonObject ?: return@map elem
                val detour = extractOutboundRefTag(obj["detour"])
                if (detour != null && detour in droppedGroupTags) {
                    dnsChanged = true
                    JsonObject(LinkedHashMap<String, JsonElement>(obj).apply { remove("detour") })
                } else {
                    elem
                }
            }
            if (dnsChanged) {
                base["dns"] = JsonObject(LinkedHashMap<String, JsonElement>(dnsElem).apply { put("servers", JsonArray(cleanedServers)) })
            }
        }
        val ntpElem = base["ntp"] as? JsonObject
        val ntpDetour = extractOutboundRefTag(ntpElem?.get("detour"))
        if (ntpElem != null && ntpDetour != null && ntpDetour in droppedGroupTags) {
            base["ntp"] = JsonObject(LinkedHashMap<String, JsonElement>(ntpElem).apply { remove("detour") })
        }
        val expElem = base["experimental"] as? JsonObject
        if (expElem != null) {
            var expMap: LinkedHashMap<String, JsonElement>? = null
            val clashApi = expElem["clash_api"] as? JsonObject
            val uiDetour = extractOutboundRefTag(clashApi?.get("external_ui_download_detour"))
            if (clashApi != null && uiDetour != null && uiDetour in droppedGroupTags) {
                expMap = LinkedHashMap(expElem)
                expMap["clash_api"] = JsonObject(LinkedHashMap<String, JsonElement>(clashApi).apply { remove("external_ui_download_detour") })
            }
            val v2rayApi = (expMap?.get("v2ray_api") ?: expElem["v2ray_api"]) as? JsonObject
            val stats = v2rayApi?.get("stats") as? JsonObject
            val statsOutbounds = stats?.get("outbounds") as? JsonArray
            if (v2rayApi != null && stats != null && statsOutbounds != null) {
                val filtered = statsOutbounds.filter { extractOutboundRefTag(it) !in droppedGroupTags }
                if (filtered.size != statsOutbounds.size) {
                    val statsMap = LinkedHashMap<String, JsonElement>(stats).apply { put("outbounds", JsonArray(filtered)) }
                    val v2rayMap = LinkedHashMap<String, JsonElement>(v2rayApi).apply { put("stats", JsonObject(statsMap)) }
                    if (expMap == null) expMap = LinkedHashMap(expElem)
                    expMap["v2ray_api"] = JsonObject(v2rayMap)
                }
            }
            if (expMap != null) {
                base["experimental"] = JsonObject(expMap)
            }
        }
        val inboundsArray = base["inbounds"] as? JsonArray
        if (inboundsArray != null) {
            val (cleanedInbounds, inbChanged) = cleanupDroppedInboundDetours(inboundsArray, droppedGroupTags)
            if (inbChanged) {
                base["inbounds"] = cleanedInbounds
            }
        }
        val sectionNestedDialers = mapOf(
            "endpoints" to listOf("derp_dialer", "wireguard_dialer", "relay_dialer"),
            "http_clients" to emptyList(),
            "certificate_providers" to listOf("http_client"),
        )
        for ((section, nestedKeys) in sectionNestedDialers) {
            val array = base[section] as? JsonArray ?: continue
            val (cleaned, changed) = cleanupDroppedDetourInArray(array, droppedGroupTags, nestedKeys)
            if (changed) {
                base[section] = cleaned
            }
        }
        val endpointsArray = base["endpoints"] as? JsonArray
        if (endpointsArray != null) {
            var epChanged = false
            val cleanedEndpoints = endpointsArray.map { elem ->
                val obj = elem as? JsonObject ?: return@map elem
                var map: LinkedHashMap<String, JsonElement>? = null
                val tlsObj = obj["tls"] as? JsonObject
                if (tlsObj != null) {
                    val (cleanedTls, tlsChanged) = cleanupDroppedInboundTlsDetours(tlsObj, droppedGroupTags)
                    if (tlsChanged) {
                        map = LinkedHashMap(obj)
                        map["tls"] = cleanedTls
                    }
                }
                val certProviderObj = (map ?: obj)["certificate_provider"] as? JsonObject
                if (certProviderObj != null) {
                    val (cleanedCp, cpChanged) = cleanupDroppedDetourInObject(certProviderObj, droppedGroupTags, listOf("http_client"))
                    if (cpChanged) {
                        if (map == null) map = LinkedHashMap(obj)
                        map["certificate_provider"] = cleanedCp
                    }
                }
                if (map != null) {
                    epChanged = true
                    JsonObject(map)
                } else {
                    elem
                }
            }
            if (epChanged) {
                base["endpoints"] = JsonArray(cleanedEndpoints)
            }
        }
        val servicesArray = base["services"] as? JsonArray
        if (servicesArray != null) {
            val (cleanedServices, svcChanged) = cleanupDroppedServiceDetours(servicesArray, droppedGroupTags)
            if (svcChanged) {
                base["services"] = cleanedServices
            }
        }
    }

    private fun cleanupDroppedDetourInObject(
        obj: JsonObject,
        droppedGroupTags: Set<String>,
        nestedDialerKeys: List<String> = emptyList(),
    ): Pair<JsonObject, Boolean> {
        var map: LinkedHashMap<String, JsonElement>? = null
        val detour = extractOutboundRefTag(obj["detour"])
        if (detour != null && detour in droppedGroupTags) {
            map = LinkedHashMap(obj)
            map.remove("detour")
        }
        for (nestedKey in nestedDialerKeys) {
            val nestedObj = (map ?: obj)[nestedKey] as? JsonObject ?: continue
            val (cleanedNested, nestedChanged) = cleanupDroppedDetourInObject(nestedObj, droppedGroupTags)
            if (nestedChanged) {
                if (map == null) map = LinkedHashMap(obj)
                map[nestedKey] = cleanedNested
            }
        }
        return if (map != null) JsonObject(map) to true else obj to false
    }

    private fun cleanupDroppedDetourInArray(
        array: JsonArray,
        droppedGroupTags: Set<String>,
        nestedDialerKeys: List<String> = emptyList(),
    ): Pair<JsonArray, Boolean> {
        var changed = false
        val updated = array.map { elem ->
            val obj = elem as? JsonObject ?: return@map elem
            val (cleaned, itemChanged) = cleanupDroppedDetourInObject(obj, droppedGroupTags, nestedDialerKeys)
            if (itemChanged) changed = true
            cleaned
        }
        return JsonArray(updated) to changed
    }

    private fun cleanupDroppedInboundTlsDetours(
        tlsObj: JsonObject,
        droppedGroupTags: Set<String>,
    ): Pair<JsonObject, Boolean> {
        var tlsMap: LinkedHashMap<String, JsonElement>? = null
        val acmeObj = tlsObj["acme"] as? JsonObject
        if (acmeObj != null) {
            val (cleanedAcme, acmeChanged) = cleanupDroppedDetourInObject(acmeObj, droppedGroupTags, listOf("http_client"))
            if (acmeChanged) {
                tlsMap = LinkedHashMap(tlsObj)
                tlsMap["acme"] = cleanedAcme
            }
        }
        val certProviderObj = (tlsMap ?: tlsObj)["certificate_provider"] as? JsonObject
        if (certProviderObj != null) {
            val (cleanedProvider, providerChanged) = cleanupDroppedDetourInObject(certProviderObj, droppedGroupTags, listOf("http_client"))
            if (providerChanged) {
                if (tlsMap == null) tlsMap = LinkedHashMap(tlsObj)
                tlsMap["certificate_provider"] = cleanedProvider
            }
        }
        val realityObj = (tlsMap ?: tlsObj)["reality"] as? JsonObject
        val realityHandshake = realityObj?.get("handshake") as? JsonObject
        if (realityObj != null && realityHandshake != null) {
            val (cleanedHs, hsChanged) = cleanupDroppedDetourInObject(realityHandshake, droppedGroupTags)
            if (hsChanged) {
                if (tlsMap == null) tlsMap = LinkedHashMap(tlsObj)
                val realityMap = LinkedHashMap<String, JsonElement>(realityObj)
                realityMap["handshake"] = cleanedHs
                tlsMap["reality"] = JsonObject(realityMap)
            }
        }
        return if (tlsMap != null) JsonObject(tlsMap) to true else tlsObj to false
    }

    private fun cleanupDroppedInboundDetours(
        inbounds: JsonArray,
        droppedGroupTags: Set<String>,
    ): Pair<JsonArray, Boolean> {
        var changed = false
        val updated = inbounds.map { elem ->
            val obj = elem as? JsonObject ?: return@map elem
            var map: LinkedHashMap<String, JsonElement>? = null
            if ((obj["type"] as? JsonPrimitive)?.contentOrNull == "tailcat") {
                val topDetour = extractOutboundRefTag(obj["detour"])
                if (topDetour != null && topDetour in droppedGroupTags) {
                    map = LinkedHashMap(obj)
                    map.remove("detour")
                }
            }
            for (nestedKey in listOf("control_dialer", "tunnel_dialer", "http_client", "handshake")) {
                val nestedObj = (map ?: obj)[nestedKey] as? JsonObject ?: continue
                val (cleanedNested, nestedChanged) = cleanupDroppedDetourInObject(nestedObj, droppedGroupTags)
                if (nestedChanged) {
                    if (map == null) map = LinkedHashMap(obj)
                    map[nestedKey] = cleanedNested
                }
            }
            val realmObj = (map ?: obj)["realm"] as? JsonObject
            val realmHc = realmObj?.get("http_client") as? JsonObject
            if (realmObj != null && realmHc != null) {
                val (cleanedHc, hcChanged) = cleanupDroppedDetourInObject(realmHc, droppedGroupTags)
                if (hcChanged) {
                    if (map == null) map = LinkedHashMap(obj)
                    val realmMap = LinkedHashMap<String, JsonElement>(realmObj)
                    realmMap["http_client"] = cleanedHc
                    map["realm"] = JsonObject(realmMap)
                }
            }
            val tlsObj = (map ?: obj)["tls"] as? JsonObject
            if (tlsObj != null) {
                val (cleanedTls, tlsChanged) = cleanupDroppedInboundTlsDetours(tlsObj, droppedGroupTags)
                if (tlsChanged) {
                    if (map == null) map = LinkedHashMap(obj)
                    map["tls"] = cleanedTls
                }
            }
            val handshakeBySni = (map ?: obj)["handshake_for_server_name"] as? JsonObject
            if (handshakeBySni != null) {
                var sniChanged = false
                val sniMap = LinkedHashMap<String, JsonElement>(handshakeBySni)
                for ((sni, hsElem) in handshakeBySni) {
                    val hsObj = hsElem as? JsonObject ?: continue
                    val (cleanedHs, hsChanged) = cleanupDroppedDetourInObject(hsObj, droppedGroupTags)
                    if (hsChanged) {
                        sniMap[sni] = cleanedHs
                        sniChanged = true
                    }
                }
                if (sniChanged) {
                    if (map == null) map = LinkedHashMap(obj)
                    map["handshake_for_server_name"] = JsonObject(sniMap)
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

    private fun cleanupDroppedServiceDetours(
        services: JsonArray,
        droppedGroupTags: Set<String>,
    ): Pair<JsonArray, Boolean> {
        var changed = false
        val updated = services.map { elem ->
            val obj = elem as? JsonObject ?: return@map elem
            var map: LinkedHashMap<String, JsonElement>? = null
            val svcType = (obj["type"] as? JsonPrimitive)?.contentOrNull
            if (svcType == "usbip-client") {
                val topDetour = extractOutboundRefTag(obj["detour"])
                if (topDetour != null && topDetour in droppedGroupTags) {
                    map = LinkedHashMap(obj)
                    map.remove("detour")
                }
            }
            for (nestedKey in listOf("control_dialer", "tunnel_dialer")) {
                val nestedObj = (map ?: obj)[nestedKey] as? JsonObject ?: continue
                val (cleanedNested, nestedChanged) = cleanupDroppedDetourInObject(nestedObj, droppedGroupTags)
                if (nestedChanged) {
                    if (map == null) map = LinkedHashMap(obj)
                    map[nestedKey] = cleanedNested
                }
            }
            val meshWith = (map ?: obj)["mesh_with"]
            when (meshWith) {
                is JsonArray -> {
                    val (cleanedMesh, meshChanged) = cleanupDroppedDetourInArray(meshWith, droppedGroupTags)
                    if (meshChanged) {
                        if (map == null) map = LinkedHashMap(obj)
                        map["mesh_with"] = cleanedMesh
                    }
                }
                is JsonObject -> {
                    val (cleanedMesh, meshChanged) = cleanupDroppedDetourInObject(meshWith, droppedGroupTags)
                    if (meshChanged) {
                        if (map == null) map = LinkedHashMap(obj)
                        map["mesh_with"] = cleanedMesh
                    }
                }
                else -> {}
            }
            val verifyUrls = (map ?: obj)["verify_client_url"]
            when (verifyUrls) {
                is JsonArray -> {
                    val (cleanedUrls, urlsChanged) = cleanupDroppedDetourInArray(verifyUrls, droppedGroupTags)
                    if (urlsChanged) {
                        if (map == null) map = LinkedHashMap(obj)
                        map["verify_client_url"] = cleanedUrls
                    }
                }
                is JsonObject -> {
                    val (cleanedUrl, urlChanged) = cleanupDroppedDetourInObject(verifyUrls, droppedGroupTags)
                    if (urlChanged) {
                        if (map == null) map = LinkedHashMap(obj)
                        map["verify_client_url"] = cleanedUrl
                    }
                }
                else -> {}
            }
            val dashboardObj = (map ?: obj)["dashboard"] as? JsonObject
            val dashboardHc = dashboardObj?.get("http_client") as? JsonObject
            if (dashboardObj != null && dashboardHc != null) {
                val (cleanedHc, hcChanged) = cleanupDroppedDetourInObject(dashboardHc, droppedGroupTags)
                if (hcChanged) {
                    if (map == null) map = LinkedHashMap(obj)
                    val dashboardMap = LinkedHashMap<String, JsonElement>(dashboardObj)
                    dashboardMap["http_client"] = cleanedHc
                    map["dashboard"] = JsonObject(dashboardMap)
                }
            }
            val tlsObj = (map ?: obj)["tls"] as? JsonObject
            if (tlsObj != null) {
                val (cleanedTls, tlsChanged) = cleanupDroppedInboundTlsDetours(tlsObj, droppedGroupTags)
                if (tlsChanged) {
                    if (map == null) map = LinkedHashMap(obj)
                    map["tls"] = cleanedTls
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

    private fun removeDroppedGroupRules(
        rules: JsonArray,
        droppedGroupTags: Set<String>,
    ): Pair<JsonArray, Boolean> {
        var changed = false
        val kept = mutableListOf<JsonElement>()
        for (elem in rules) {
            val obj = elem as? JsonObject
            if (obj == null) {
                kept.add(elem)
                continue
            }
            val outboundTag = extractOutboundRefTag(obj["outbound"])
            if (outboundTag != null && outboundTag in droppedGroupTags) {
                changed = true
                continue
            }
            val nested = obj["rules"] as? JsonArray
            if (nested != null) {
                val (cleanedNested, nestedChanged) = removeDroppedGroupRules(nested, droppedGroupTags)
                if (nestedChanged) {
                    changed = true
                    val map = LinkedHashMap<String, JsonElement>(obj)
                    map["rules"] = cleanedNested
                    kept.add(JsonObject(map))
                    continue
                }
            }
            kept.add(elem)
        }
        return JsonArray(kept) to changed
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

    private fun canonicalWithoutTag(obj: JsonObject): String {
        val normalized = LinkedHashMap<String, JsonElement>(obj)
        normalized.remove("tag")
        return canonicalizeJson(JsonObject(normalized)).toString()
    }

    private fun fingerprint(
        outbound: JsonObject,
        profileProxyByTag: Map<String, JsonObject> = emptyMap(),
        profileBuiltInByTag: Map<String, JsonObject> = emptyMap(),
        visited: Set<String> = emptySet(),
        ignoredDetourTags: Set<String> = emptySet(),
    ): String {
        val normalized = LinkedHashMap<String, JsonElement>(outbound)
        normalized.remove("tag")
        fun applyResolvedDetour(targetMap: LinkedHashMap<String, JsonElement>, detourElem: JsonElement?) {
            val detourTag = extractOutboundRefTag(detourElem)
            if (detourTag != null && detourTag in ignoredDetourTags) {
                // Secondary profile group detours are stripped during merge; ignore them when
                // computing deduplication fingerprints so nodes compare by effective runtime behavior.
                targetMap.remove("detour")
                return
            }
            if (detourTag == null || detourTag in visited) return
            val upstream = profileProxyByTag[detourTag] ?: profileBuiltInByTag[detourTag] ?: return
            val upstreamFp = fingerprint(upstream, profileProxyByTag, profileBuiltInByTag, visited + detourTag, ignoredDetourTags)
            targetMap["detour"] = when (detourElem) {
                is JsonObject -> {
                    val updated = LinkedHashMap<String, JsonElement>(detourElem)
                    updated["tag"] = JsonPrimitive("__detour_fp__:$upstreamFp")
                    JsonObject(updated)
                }
                else -> JsonPrimitive("__detour_fp__:$upstreamFp")
            }
        }
        if (normalized.containsKey("detour")) {
            applyResolvedDetour(normalized, normalized["detour"])
        }
        val httpClientObj = normalized["http_client"] as? JsonObject
        if (httpClientObj != null && httpClientObj.containsKey("detour")) {
            val hcMap = LinkedHashMap<String, JsonElement>(httpClientObj)
            applyResolvedDetour(hcMap, httpClientObj["detour"])
            normalized["http_client"] = JsonObject(hcMap)
        }
        val realmObj = normalized["realm"] as? JsonObject
        val realmHcObj = realmObj?.get("http_client") as? JsonObject
        if (realmObj != null && realmHcObj != null && realmHcObj.containsKey("detour")) {
            val hcMap = LinkedHashMap<String, JsonElement>(realmHcObj)
            applyResolvedDetour(hcMap, realmHcObj["detour"])
            val realmMap = LinkedHashMap<String, JsonElement>(realmObj)
            realmMap["http_client"] = JsonObject(hcMap)
            normalized["realm"] = JsonObject(realmMap)
        }
        val canonical = canonicalizeJson(JsonObject(normalized)).toString()
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }
}
