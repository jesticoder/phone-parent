package com.phoneparent.webblock

/**
 * The built-in half of WebBlock's blocklist: well-known DNS-over-HTTPS / DNS-over-TLS resolvers,
 * whose hostnames ([HOSTNAMES]) WebBlock answers NXDOMAIN to whenever it runs, alongside the
 * user's own list, and whose addresses ([ADDRESSES]) it routes into its tun.
 *
 * A browser with its own secure DNS (Firefox's "DNS over HTTPS", a Chromium browser's "Use secure
 * DNS") resolves every site through such a resolver over HTTPS, so those lookups never reach
 * the tun and the user's list never sees them — measured on the emulator: Firefox on "Max
 * Protection" with Cloudflare loaded a blocked site that system DNS answered NXDOMAIN. But the
 * browser first has to look up the resolver's own hostname through system DNS, i.e. through
 * WebBlock. Refusing that lookup makes secure DNS unusable: a browser in a fallback mode
 * (Firefox's Default/Increased Protection, Chrome's automatic mode) drops back to system DNS and
 * so to the user's list, and one in a strict mode (Firefox's Max Protection, Chrome's secure
 * mode) can resolve nothing at all — failing closed, never open.
 *
 * Chrome itself already turns its secure DNS off and greys the setting out on a Device Owner
 * phone ("This setting is disabled on managed browsers"), even when a secure mode was chosen
 * before provisioning (measured), so this list is what covers every other browser.
 *
 * DoH addressed by IP literal (Firefox's custom provider `https://8.8.8.8/dns-query`, measured
 * loading a blocked site) needs no name lookup at all, so [ADDRESSES] covers the same resolvers'
 * IPv4 addresses by routing them into the tun instead (see [WebBlockVpnService]).
 *
 * Not covered: a resolver missing from both lists (a custom DoH URL with an unlisted hostname or
 * address), and an IPv6 literal, since the tun carries no IPv6 at all.
 *
 * Each entry also blocks its subdomains ([BlockList]'s rule), so `cloudflare-dns.com` covers
 * `mozilla.cloudflare-dns.com` and `chrome.cloudflare-dns.com`. Entries are the resolvers'
 * dedicated hostnames, never a provider's whole site (`quad9.net`, `nextdns.io`), so nothing
 * but resolving through them is lost.
 */
object EncryptedDnsResolvers {

    val HOSTNAMES: Set<String> = setOf(
        // Firefox's canary: NXDOMAIN here tells Firefox not to switch DoH on by default.
        "use-application-dns.net",
        // Google
        "dns.google",
        // Cloudflare: Firefox's and Chrome's own endpoints are subdomains of the first.
        "cloudflare-dns.com",
        "one.one.one.one",
        // Quad9
        "dns.quad9.net",
        "dns9.quad9.net",
        "dns10.quad9.net",
        "dns11.quad9.net",
        "dns12.quad9.net",
        // NextDNS (Firefox's second built-in provider, firefox.dns.nextdns.io, and per-user ids)
        "dns.nextdns.io",
        // OpenDNS / Cisco Umbrella
        "doh.opendns.com",
        "doh.familyshield.opendns.com",
        "doh.umbrella.com",
        "dns.umbrella.com",
        // AdGuard
        "dns.adguard.com",
        "dns-family.adguard.com",
        "dns-unfiltered.adguard.com",
        "dns.adguard-dns.com",
        // CleanBrowsing
        "doh.cleanbrowsing.org",
        "family-filter-dns.cleanbrowsing.org",
        "adult-filter-dns.cleanbrowsing.org",
        "security-filter-dns.cleanbrowsing.org",
        // Mullvad (base., adblock., family., ... are subdomains)
        "dns.mullvad.net",
        // Control D
        "dns.controld.com",
        "freedns.controld.com",
        // Other providers, including the rest of Chromium's built-in secure DNS list
        "doh.xfinity.com",
        "doh.dns.sb",
        "dot.sb",
        "dns.switch.ch",
        "private.canadianshield.cira.ca",
        "protected.canadianshield.cira.ca",
        "family.canadianshield.cira.ca",
        "dns.alidns.com",
        "doh.pub",
        "dot.pub",
        "doh.360.cn",
        "dns.digitale-gesellschaft.ch",
        "odvr.nic.cz"
    )

    /**
     * The well-known resolvers' IPv4 addresses. [WebBlockVpnService] routes each one into the tun,
     * which answers port-53 queries itself (filtered, like any other) and drops every other
     * packet, so DoH/DoT to these addresses fails while plain DNS to them still works, filtered.
     * Only ever addresses that exist to serve DNS: anything else on them would break too.
     * Every entry must be a valid IPv4 literal, or `establish()` throws and WebBlock never starts.
     */
    val ADDRESSES: Set<String> = setOf(
        // Google
        "8.8.8.8", "8.8.4.4",
        // Cloudflare (1.1.1.1 is also WebBlockVpnService's upstream), incl. its filtered variants
        "1.1.1.1", "1.0.0.1", "1.1.1.2", "1.0.0.2", "1.1.1.3", "1.0.0.3",
        // Quad9
        "9.9.9.9", "149.112.112.112", "9.9.9.10", "149.112.112.10", "9.9.9.11", "149.112.112.11",
        // OpenDNS
        "208.67.222.222", "208.67.220.220", "208.67.222.123", "208.67.220.123",
        // AdGuard
        "94.140.14.14", "94.140.15.15", "94.140.14.15", "94.140.15.16", "94.140.14.140", "94.140.14.141",
        // CleanBrowsing
        "185.228.168.9", "185.228.169.9", "185.228.168.10", "185.228.169.11",
        "185.228.168.168", "185.228.169.168"
    )

    /** What WebBlock actually blocks: the user's [userDomains] plus [HOSTNAMES]. */
    fun blockListFor(userDomains: Set<String>): BlockList = BlockList(userDomains + HOSTNAMES)
}
