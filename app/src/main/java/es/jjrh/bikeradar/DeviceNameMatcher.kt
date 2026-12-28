// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

/**
 * The single home of every device-name heuristic. The same vocabulary
 * used to be duplicated across the service, the scan receiver, and four
 * UI screens, each with a slightly different word list - so a device
 * the service would happily link could simultaneously read as "Not
 * paired" on the home screen.
 *
 * Most differ in width because their consumers carry different risk;
 * [isRadarName] and [isRearAdvert] are the same on purpose:
 *
 *  - [isRearAdvert] gates the LIVE radar link. Conservative on purpose:
 *    linking the wrong device streams a confidently-wrong "all clear",
 *    so only names that are unambiguously a rear unit pass. A radar the
 *    advert matcher misses can still be pinned explicitly
 *    ([es.jjrh.bikeradar.data.Prefs.radarMac]); the pin overrides this
 *    matcher in the link path.
 *  - [isRadarName] is [isRearAdvert] for a name that may be absent: the radar
 *    chooser, every UI "is a radar paired?" and the radar's battery rows. It
 *    must not be wider: the no-radar warning reads it, so a wider name arms a
 *    warning and shows "paired" over a radar that never links
 *    (`aRadarNameEqualsWhatIsRearAdvertAccepts`). Nor wider than
 *    [isKnownAccessory], which gates every unpinned route to the link: "rear"
 *    counts only in a name that gate accepts, so a bare "Rear light" is not a
 *    radar (the same test, and `rtlCountsOnlyBeforeADigit`).
 *    A bonded name it misses is offered behind "my radar isn't listed", unless
 *    it is a front camera, the saved dashcam or the eBike.
 *  - [isUnambiguousRadar] excludes rear units from the DASHCAM picker
 *    without excluding the front cameras that share the same vendor
 *    word ("Varia Vue" must stay offerable as a dashcam). The battery
 *    read uses the same predicate to decide what counts as a radar, and
 *    [isFrontCamera] is built on it, so widening it changes all three.
 *  - [isFrontCamera] keeps those same cameras out of the radar pick lists.
 *    It also excludes every [isRearAdvert] name, so widening that matcher
 *    changes the pick lists too.
 *  - [isKnownAccessory] decides which advert sightings wake the battery-read
 *    path at all (radar or dashcam), and so which unpinned names can reach the
 *    link. A pinned radar MAC bypasses it (see [BatteryScanReceiver]).
 *  - [isEBikeName] finds the Bosch eBike among bonded devices, for the
 *    status reader and to keep it out of the radar pick lists.
 *
 * Vendor words appear here as device-name-matching literals only (the
 * hardware advertises them - e.g. the radar's local name is literally
 * "RearVue8"); they stay out of class/file/API names per the repo
 * naming rules.
 */
object DeviceNameMatcher {

    // "rtl" only before a digit, after at most one separator (RTL515):
    // ordinary words carry it too, "Turtle" among them
    // (`rtlCountsOnlyBeforeADigit`).
    private val RTL_MODEL = Regex("rtl[ _-]?[0-9]")

    /** Live-advert link gate for the rear radar (see class KDoc). */
    fun isRearAdvert(name: String): Boolean {
        val n = name.lowercase()
        return n.contains(RTL_MODEL) || (n.contains("rear") && isKnownAccessory(name))
    }

    /** Whether [name] is a radar's, meaning what [isRearAdvert] accepts (see
     *  class KDoc). */
    fun isRadarName(name: String?): Boolean = name != null && isRearAdvert(name)

    /** True when the name cannot be a front camera - used to keep rear
     *  units out of the dashcam picker while leaving "...Vue..." front
     *  cameras offerable. Says nothing about the link: it takes vendor-word
     *  names [isRadarName] refuses. */
    fun isUnambiguousRadar(name: String): Boolean {
        val n = name.lowercase()
        return n.contains("rearvue") ||
            n.contains(RTL_MODEL) ||
            (n.contains("varia") && !n.contains("vue"))
    }

    /** A "...Vue..." name that is not a rear unit: a front camera. Kept out of
     *  every list a rider picks the RADAR from. A name [isRearAdvert] accepts
     *  is never one, however "rear" and "vue" are spaced. */
    fun isFrontCamera(name: String): Boolean = name.lowercase().contains("vue") && !isUnambiguousRadar(name) && !isRearAdvert(name)

    /** Any device class the battery-scan path cares about (rear radar
     *  or front camera/light), by advertised name. */
    fun isKnownAccessory(name: String): Boolean {
        val n = name.lowercase()
        return n.contains("varia") ||
            n.contains("vue") ||
            n.contains("rearvue") ||
            n.contains(RTL_MODEL) ||
            n.contains("garmin")
    }

    /** A bonded Bosch eBike: it names itself "smart system eBike"; either
     *  half matches, so naming variants still resolve. */
    fun isEBikeName(name: String?): Boolean = name != null &&
        (name.contains("ebike", ignoreCase = true) || name.contains("smart system", ignoreCase = true))
}
