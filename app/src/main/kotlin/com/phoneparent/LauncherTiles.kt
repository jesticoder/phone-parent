package com.phoneparent

/**
 * Pure choice of which accessible packages become tiles on the boring HOME.
 *
 * The launcher's own package ([ownPackage]) is always excluded: com.phoneparent is a pinned
 * never-blocked entry, so [com.phoneparent.policy.PolicyEngine.accessiblePackages] always
 * contains it, and its only launchable surface is the phase-1 debug grant screen. Surfacing a
 * tap-path to that on the child-facing HOME would let the supervised user hand-grant any
 * suspended app and defeat the whole policy, so it can never be a tile.
 */
internal object LauncherTiles {
    fun tilePackages(accessible: Set<String>, ownPackage: String): Set<String> =
        accessible - ownPackage
}
