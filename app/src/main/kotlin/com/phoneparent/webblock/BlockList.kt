package com.phoneparent.webblock

/**
 * The configurable domain blocklist WebBlock's DNS filtering checks each query against (PLAN.md:
 * "DNS-level blocking of a configurable list; no TLS inspection"). Pure, no Android dependency,
 * so it's unit tested directly the same way `PolicyDecider` is. A domain on the list blocks
 * itself and every subdomain (`tiktok.com` also blocks `www.tiktok.com`), since that's how a
 * browser or app actually resolves the sites people mean to name.
 */
class BlockList(domains: Set<String>) {
    /** The normalized (lowercased, trailing-dot-free, non-empty) domains this list blocks. */
    val domains: Set<String> = domains.mapNotNullTo(mutableSetOf()) { normalize(it).ifEmpty { null } }

    fun isBlocked(queryName: String): Boolean {
        val name = normalize(queryName)
        if (name.isEmpty()) return false
        return domains.any { blocked -> name == blocked || name.endsWith(".$blocked") }
    }

    private fun normalize(domain: String): String = domain.trim().lowercase().removeSuffix(".")

    companion object {
        /** Splits on whitespace, commas, and newlines, so it accepts a one-per-line list, a
         *  comma-separated one, or whatever a plain text field gives back. */
        fun parse(text: String): BlockList =
            BlockList(text.split(',', '\n', '\r', '\t', ' ').filter { it.isNotBlank() }.toSet())
    }
}
