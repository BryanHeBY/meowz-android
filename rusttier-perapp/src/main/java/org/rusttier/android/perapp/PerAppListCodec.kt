// Export and parse plain-text per-app package lists.
package org.rusttier.android.perapp

/** Parsed plain-text import: [selectionMode] is null when the text had no mode header. */
data class ParsedPerAppList(
    val selectionMode: PerAppSelectionMode?,
    val packages: Set<String>,
    val invalidCount: Int = 0,
)

object PerAppListCodec {
    fun encode(selectionMode: PerAppSelectionMode, packages: Collection<String>): String {
        val header = when (selectionMode) {
            PerAppSelectionMode.Proxy -> "proxy"
            PerAppSelectionMode.Bypass -> "bypass"
        }
        val clean = packages.asSequence()
            .map(String::trim)
            .filter(PerAppPolicy::isValidPackageName)
            .toSortedSet()
        return (listOf(header) + clean).joinToString("\n")
    }

    fun encode(policy: PerAppPolicy): String = encode(policy.toUiSelectionMode(), policy.packages)

    /**
     * Parse clipboard or shared text into an optional mode override and deduplicated valid packages.
     * Returns null when no usable lines remain.
     */
    fun parse(text: String): ParsedPerAppList? {
        val lines = text.removePrefix("\uFEFF")
            .lines()
            .map(String::trim)
            .filter { it.isNotEmpty() && !it.startsWith('#') }
        if (lines.isEmpty()) return null
        val (mode, rawPackages) = when (lines.first().lowercase()) {
            "proxy", "allow", "false" -> PerAppSelectionMode.Proxy to lines.drop(1)
            "bypass", "exclude", "true" -> PerAppSelectionMode.Bypass to lines.drop(1)
            else -> null to lines
        }
        val packages = sortedSetOf<String>()
        var invalid = 0
        for (raw in rawPackages) {
            if (PerAppPolicy.isValidPackageName(raw)) packages.add(raw) else invalid++
            if (packages.size > PerAppPolicy.MAX_PACKAGES) return null
        }
        // A header alone is an explicit empty export. Non-empty but unusable input is not.
        if (rawPackages.isNotEmpty() && packages.isEmpty()) return null
        return ParsedPerAppList(mode, packages, invalid)
    }
}
