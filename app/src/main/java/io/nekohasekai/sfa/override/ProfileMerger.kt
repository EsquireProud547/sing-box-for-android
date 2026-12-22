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
    private val builtInTypes = setOf("direct", "block", "dns")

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
        usedTags.addAll(groupTags)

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
            mergedOutbounds.add(
                0,
                JsonObject(
                    mapOf(
                        "type" to JsonPrimitive("selector"),
                        "tag" to JsonPrimitive("proxy"),
                        "outbounds" to JsonArray(keptNodeTags.map { JsonPrimitive(it) }),
                    ),
                ),
            )
        } else {
            val rebuiltGroups = existingGroups.map { grp ->
                val grpMap = LinkedHashMap<String, JsonElement>(grp)
                val rawOldMembers = (grp["outbounds"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    ?: emptyList()
                val preservedNonNodeMembers = rawOldMembers.filter { it in groupTags || it in builtInTags }
                val hadProxyNodes = rawOldMembers.any { it !in groupTags && it !in builtInTags }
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
        return YamlJsonCodec.prettyJson(JsonObject(base))
    }

    private fun fingerprint(outbound: JsonObject): String {
        val normalized = LinkedHashMap<String, JsonElement>(outbound)
        normalized.remove("tag")
        val canonical = JsonObject(normalized.toSortedMap()).toString()
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }
}
