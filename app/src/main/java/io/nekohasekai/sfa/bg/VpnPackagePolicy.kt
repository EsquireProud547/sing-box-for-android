package io.nekohasekai.sfa.bg

/**
 * Resolves TUN package filters into the single list Android's VpnService.Builder accepts.
 *
 * VpnService.Builder throws UnsupportedOperationException when both addAllowedApplication
 * and addDisallowedApplication are called. sing-box merges profile include/exclude lists
 * with the app's per-app override, so both can be non-empty for the same TUN inbound.
 */
data class VpnPackagePlan(
    val allowed: List<String>,
    val disallowed: List<String>,
    val droppedDisallowed: List<String>,
)

object VpnPackagePolicy {
    fun resolve(
        includePackage: List<String>,
        excludePackage: List<String>,
    ): VpnPackagePlan {
        val include = includePackage.mapNotNull(::normalize).distinct()
        val exclude = excludePackage.mapNotNull(::normalize).distinct()
        if (include.isNotEmpty()) {
            // Include mode is the more restrictive filter and Android cannot combine it with
            // addDisallowedApplication. Honor overlapping exclusions by subtracting exclude from
            // include when at least one allowed package remains (avoiding empty-list inversion).
            val excludeSet = exclude.toSet()
            val effectiveAllowed = include.filterNot { it in excludeSet }
            return if (effectiveAllowed.isNotEmpty()) {
                val includeSet = include.toSet()
                VpnPackagePlan(
                    allowed = effectiveAllowed,
                    disallowed = emptyList(),
                    droppedDisallowed = exclude.filterNot { it in includeSet },
                )
            } else {
                VpnPackagePlan(allowed = include, disallowed = emptyList(), droppedDisallowed = exclude)
            }
        }
        return VpnPackagePlan(allowed = emptyList(), disallowed = exclude, droppedDisallowed = emptyList())
    }

    private fun normalize(raw: String): String? = raw.substringBefore('#').trim().takeIf { it.isNotEmpty() }
}
