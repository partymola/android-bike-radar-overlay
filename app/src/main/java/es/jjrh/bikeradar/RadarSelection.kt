// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import es.jjrh.bikeradar.data.Prefs
import java.util.Locale

/**
 * Radar device-selection policy (hybrid). The app finds the rear radar by
 * NAME-MATCH by default - zero config for the common rider with a single
 * radar. A rider who keeps more than one radar bonded (a spare, or a second
 * bike) can pin THIS bike's radar explicitly; [es.jjrh.bikeradar.data.Prefs.radarMac]
 * then overrides the name-match so a sighting links only the pinned
 * rear-facing safety device, not another (a confidently-wrong "all clear" from
 * a radar that isn't on this bike is the failure this guards against). A pin
 * changed while a link runs moves it, unless the bonded read fails
 * ([shouldReplaceLink], `BikeRadarServiceRadarPinTest.aPinChangedWhileLinkedMovesTheLink`).
 *
 * The override is a SOFT preference: if the chosen MAC is no longer bonded
 * (e.g. a re-pair changed the address), selection falls back to name-match
 * rather than stranding the rider with no radar. An empty bonded read is not
 * that: it may be a failed read, so only the pin links then.
 *
 * The decision function [shouldLinkRadar] is pure so the fallback matrix is
 * unit-tested without a Bluetooth stack.
 */
object RadarSelection {

    /** [DeviceNameMatcher.isRadarName]. Used for the status surfaces
     *  ([hasLinkableRadar]), the radar chooser ([choosableRadars]) and the
     *  unpinned battery reading ([radarBattery]). */
    fun isRadarName(name: String?): Boolean = DeviceNameMatcher.isRadarName(name)

    /**
     * Whether the scan sighting `(mac, nameMatchesRadar)` is THE radar to link.
     *
     * - A [chosenMac] that is still present in [bondedRadarMacs] WINS: only that
     *   exact MAC links; other name-matching radars are ignored. This is the
     *   anti-wrong-radar guard for the multi-radar-bonded case.
     * - An empty [bondedRadarMacs] with a choice stored links only the choice:
     *   Bluetooth off and a refused read both list nothing, so it cannot say
     *   the pin is gone (`an empty bonded read with a pin links no other radar`).
     * - Otherwise (no choice stored, or the stored choice is no longer bonded)
     *   fall back to name-match - identical to the pre-override behaviour.
     *
     * [nameMatchesRadar] is supplied by the caller so the live advert path can
     * keep using its own matcher and the fallback stays exactly the legacy
     * behaviour.
     */
    fun shouldLinkRadar(
        mac: String,
        nameMatchesRadar: Boolean,
        chosenMac: String?,
        bondedRadarMacs: Set<String>,
    ): Boolean = if (pinHolds(chosenMac, bondedRadarMacs)) mac.equals(chosenMac, ignoreCase = true) else nameMatchesRadar

    /** Whether a stored pin still decides: it is in [bondedMacs], or the list is
     *  empty, which may be a failed read rather than a pin gone. One rule for
     *  [shouldLinkRadar] and [radarBattery], so the two cannot part. */
    fun pinHolds(chosenMac: String?, bondedMacs: Collection<String>): Boolean = chosenMac != null &&
        (bondedMacs.isEmpty() || bondedMacs.any { it.equals(chosenMac, ignoreCase = true) })

    /**
     * Whether a link running to [linkedMac] must move to [pinMac]: only when a
     * pin is set, bonded in [bondedMacs] now, and is another device. A failed
     * bonded read is empty, so it never cuts a working link
     * (`an empty bonded read never moves a running link`). Pinned in
     * `RadarSelectionTest` and, on the live link, `RadarLinkChoosingRadarTest`.
     */
    fun shouldReplaceLink(linkedMac: String?, pinMac: String?, bondedMacs: Set<String>): Boolean = linkedMac != null &&
        pinMac != null &&
        !linkedMac.equals(pinMac, ignoreCase = true) &&
        bondedMacs.any { it.equals(pinMac, ignoreCase = true) }

    /**
     * Whether a link to [mac] may start: [bondedMacs] holds it, or is empty.
     * In AOSP, `getBondedDevices` returns an empty set unless the adapter is
     * on, and a device joins the paired list before its pairing broadcast is
     * sent, so a non-empty list is taken as complete; an empty one may be
     * Bluetooth off or a refused read (`a radar starts only if a readable paired
     * list holds it`).
     */
    fun mayStartLink(mac: String, bondedMacs: Set<String>): Boolean = bondedMacs.isEmpty() || bondedMacs.any { it.equals(mac, ignoreCase = true) }

    /**
     * Whether this bike's radar reports distance only: a legacy stream is on
     * [source], or no stream is and [rememberedMac] (`Prefs.rangeOnlyRadarMac`)
     * is the radar that would link: the pin when [pinHolds], else the only one
     * of the [choosableRadars]. An empty [allBonded] that [listReadable] says
     * was read means nothing is paired, so no; one that could not be read keeps
     * the remembered radar, or the pin's. With two radars and no pick on a
     * readable list either may link, so neither is called distance only
     * (`with two radars and no pick neither is distance only`). A full stream
     * ignores the remembered radar. The Settings list and the radar, Alerts,
     * Overlay, Close passes, Light auto-mode and Experimental screens all ask
     * this, so no two can disagree (`SettingsRadarDeviceStatusTest`,
     * `SettingsRadarOverlayFadeTest`, `SettingsDistanceOnlyNoEffectTest`). The
     * home close-pass card asks [lastRideDistanceOnly].
     */
    fun reportsDistanceOnly(source: DataSource, rememberedMac: String?, chosenMac: String?, allBonded: List<BondedRadar>, listReadable: Boolean): Boolean {
        if (!lastRideDistanceOnly(source, rememberedMac, chosenMac, allBonded, listReadable)) return false
        return source == DataSource.V1 ||
            allBonded.isEmpty() ||
            pinHolds(chosenMac, allBonded.map { it.mac }) ||
            choosableRadars(allBonded).singleOrNull()?.mac.equals(rememberedMac, ignoreCase = true)
    }

    /**
     * [reportsDistanceOnly] for the home close-pass card, which describes the
     * ride just ridden rather than the radar that links next: with no stream,
     * the remembered radar counts while it is still paired and no pick is on
     * another device, among however many radars (`ClosePassCardStoredRadarTest`).
     */
    fun lastRideDistanceOnly(source: DataSource, rememberedMac: String?, chosenMac: String?, allBonded: List<BondedRadar>, listReadable: Boolean): Boolean {
        if (source == DataSource.V1) return true
        if (source != DataSource.NONE || rememberedMac == null) return false
        if (allBonded.isEmpty() && listReadable) return false
        val pairedMacs = allBonded.mapTo(HashSet()) { it.mac }
        return if (pinHolds(chosenMac, pairedMacs)) rememberedMac.equals(chosenMac, ignoreCase = true) else mayStartLink(rememberedMac, pairedMacs)
    }

    /**
     * Whether a link running to [linkedMac] gives way to [targetMac]: only when
     * [bondedMacs] holds the target and the linked radar could not start now,
     * which makes the list non-empty and the target another address. An empty
     * list therefore never replaces
     * (`a link gives way only to a listed radar while it is unlisted`).
     */
    fun shouldReplaceUnpairedLink(linkedMac: String?, targetMac: String, bondedMacs: Set<String>): Boolean = linkedMac != null &&
        !mayStartLink(linkedMac, bondedMacs) &&
        bondedMacs.any { it.equals(targetMac, ignoreCase = true) }

    /**
     * The name a link to [pinMac] starts under: the sighting's own name when
     * the sighting is that radar, else the bonded name, else [UNNAMED_RADAR].
     * A guess (`DeviceStarter.startRadarIfIdle`) passes the radar name the
     * cache holds, if any, as a sighting's. Never an address:
     * [bondedDevices] stands one in for a device with no readable name, and
     * this name reaches the journal and the logs
     * (`a pinned link is never named after its address`).
     */
    fun pinnedLinkName(pinMac: String, sightedMac: String?, sightedName: String?, allBonded: List<BondedRadar>): String {
        val sighted = sightedName?.takeIf { sightedMac.equals(pinMac, ignoreCase = true) && it.isNotBlank() && !it.equals(pinMac, ignoreCase = true) }
        val bonded = allBonded.firstOrNull { it.mac.equals(pinMac, ignoreCase = true) }?.name
            ?.takeIf { it.isNotBlank() && !it.equals(pinMac, ignoreCase = true) }
        return sighted ?: bonded ?: UNNAMED_RADAR
    }

    /** What [pinnedLinkName] calls a pinned device with no readable name. */
    const val UNNAMED_RADAR = "radar"

    /** More than one bonded radar means the name-match is ambiguous and the UI
     *  should prompt the rider to pick which one is on this bike. */
    fun isAmbiguous(bondedRadarMacs: Set<String>): Boolean = bondedRadarMacs.size > 1

    /**
     * Is there a radar for this bike to talk to at all?
     *
     * This is the ONE definition of "the rider has a radar", and every surface
     * that reports link state must use it, because on a readable paired list it
     * follows [shouldLinkRadar]: a bonded pin wins, else a radar name. Two ways a
     * narrower test gets it wrong, and both report "Not paired" about a radar
     * that is delivering targets:
     *
     *  - A name-match over the bonded list misses the "my radar isn't listed"
     *    escape hatch, where the pinned device's name never matches.
     *  - Requiring a single RESOLVED radar misses the ambiguous case: with two
     *    bonded and none pinned, [shouldLinkRadar] falls back to name-match and
     *    links one, so the rider has cover even though nothing says which unit
     *    it came from.
     *
     * This IS adapter-dependent, unavoidably: [bondedDevices] reads
     * `getBondedDevices`, which returns an empty set while the adapter is off,
     * so with the radio down the app cannot tell a bondless phone from a
     * bonded one and this returns false either way. Callers that also gate on
     * the radio are agreeing with that rather than adding to it. Do not
     * describe this as radio-independent. It is also where this parts from
     * [shouldLinkRadar], which links a pin through an empty read.
     */
    fun hasLinkableRadar(allBonded: List<BondedRadar>, chosenMac: String?): Boolean = allBonded.any { it.mac.equals(chosenMac, ignoreCase = true) } ||
        allBonded.any { isRadarName(it.name) }

    /**
     * WHICH radar this bike is pinned to, by name, or null when that is not
     * settled - none bonded, or several radars bonded with none pinned.
     *
     * Only for naming the device on its own screen, never for deciding whether
     * the rider has cover: null here means "cannot say which", not "there is
     * none", and the ambiguous case still streams. [hasLinkableRadar] is the
     * question the status surfaces ask.
     */
    fun activeRadarName(allBonded: List<BondedRadar>, chosenMac: String?): String? = activeRadar(allBonded, chosenMac)?.name

    /** The device [activeRadarName] names, and the one the service starts a link
     *  to with no sighting (`DeviceStarter.startRadarIfIdle`), so null must
     *  stay the answer for several with no pin
     *  (`BikeRadarServiceRadarPinTest.aPinSetWhileNoLinkRunsStartsALinkToIt`). */
    fun activeRadar(allBonded: List<BondedRadar>, chosenMac: String?): BondedRadar? {
        // The pin resolves against ALL bonded devices, not the name-matched
        // subset, which is what makes the escape hatch work.
        val pinned = allBonded.firstOrNull { it.mac.equals(chosenMac, ignoreCase = true) }
        if (pinned != null) return pinned
        // A front camera sharing the vendor word is never named as the radar
        // (`a front camera beside the radar does not unsettle it`,
        // `a front camera alone is not named as the radar`).
        return choosableRadars(allBonded).singleOrNull()
    }

    /**
     * The battery reading of this bike's radar, for its battery rows and the
     * cross-app answer. A pin answers with the reading under its own name, or
     * nothing, since only it links (`RadarRowBatteryTest`); the bus is keyed by
     * name, so two radars sharing a name share a reading. A pin the list shows gone
     * falls back, as [shouldLinkRadar] does, to the first entry with a radar name
     * (`aPinNoLongerBondedAnswersWithTheRadarThatLinks`). An empty list may be a
     * failed read, so it keeps the pin, as [shouldLinkRadar] does: with Bluetooth
     * off the answer can be the pin's last figure, and a pin unpaired with
     * nothing else paired keeps answering it (`anEmptyBondedReadKeepsThePin`).
     */
    fun radarBattery(entries: Map<String, BatteryEntry>, allBonded: List<BondedRadar>, chosenMac: String?): BatteryEntry? {
        if (chosenMac == null || !pinHolds(chosenMac, allBonded.map { it.mac })) {
            return entries.values.firstOrNull { isRadarName(it.name) }
        }
        val slug = BikeRadarService.macToSlug[chosenMac] ?: BikeRadarService.macToSlug[chosenMac.uppercase(Locale.ROOT)]
        return slug?.let { entries[it] }
    }

    /** The paired list for [radarBattery]: none without a pin, which never reads it. */
    fun bondedForBattery(ctx: Context, chosenMac: String?): List<BondedRadar> = if (chosenMac == null) emptyList() else bondedDevices(ctx)

    /** The radars a rider chooses between: every name [isRadarName] accepts, so
     *  a front camera never (`a front camera is never offered as the radar`),
     *  nor a device named only by "rear"
     *  (`a device named only by rear is not a radar, and can be picked`). */
    fun choosableRadars(allBonded: List<BondedRadar>): List<BondedRadar> = allBonded.filter { isRadarName(it.name) }

    /**
     * Whether to list the [choosableRadars]: when more than one is bonded, or
     * when the pin is on another bonded device while one is, so a wrong pick
     * made through "my radar isn't listed" can be undone
     * (`a pin on another bonded device offers the one named radar back`).
     */
    fun shouldOfferChooser(allBonded: List<BondedRadar>, chosenMac: String?): Boolean = choosableRadars(allBonded).size > 1 || pinOffNamedRadars(allBonded, chosenMac) != null

    /**
     * The pinned device, when it is a bonded device other than the
     * [choosableRadars] while one of those is paired; else null
     * (`a pin off the named radars is the pinned device, while one is paired`).
     * [shouldOfferChooser] then always has the named radar to offer back
     * (`a pin off the named radars is always offered the chooser`).
     */
    fun pinOffNamedRadars(allBonded: List<BondedRadar>, chosenMac: String?): BondedRadar? {
        val pinned = allBonded.firstOrNull { it.mac.equals(chosenMac, ignoreCase = true) } ?: return null
        val named = choosableRadars(allBonded)
        return pinned.takeIf { named.isNotEmpty() && pinned !in named }
    }

    /** Every bonded device except the ones the app already knows are something
     *  else: [knownOtherMacs] (the dashcam, the eBike) and anything named as a
     *  front camera, saved as the dashcam or not
     *  (`the dashcam, the eBike and front cameras are never offered as the radar`). */
    fun pickableDevices(allBonded: List<BondedRadar>, knownOtherMacs: List<String?>): List<BondedRadar> = allBonded.filterNot { dev ->
        DeviceNameMatcher.isFrontCamera(dev.name) || knownOtherMacs.any { it.equals(dev.mac, ignoreCase = true) }
    }

    /** The devices behind Settings' "my radar isn't listed": the
     *  [pickableDevices] that are not [choosableRadars], which the chooser
     *  above them already lists. */
    fun unlistedDevices(allBonded: List<BondedRadar>, knownOtherMacs: List<String?>): List<BondedRadar> = pickableDevices(allBonded, knownOtherMacs) - choosableRadars(allBonded).toSet()

    /** The eBike's address in [allBonded], kept out of the pick lists, from
     *  the list a screen already holds rather than a second adapter read. */
    fun eBikeMac(allBonded: List<BondedRadar>): String? = allBonded.firstOrNull { DeviceNameMatcher.isEBikeName(it.name) }?.mac

    /**
     * Whether setup offers its device pick: until the active radar's name can
     * only be a rear unit ([DeviceNameMatcher.isUnambiguousRadar]). So it stays
     * while none is settled, while the pin sits on another device, so a wrong
     * pick can be changed on the screen it was made on, and while the radar is
     * known only by a wider name such as "Rear Vue" spaced
     * (`setup keeps the pick for a radar whose name could be something else`).
     */
    fun setupOffersPick(allBonded: List<BondedRadar>, chosenMac: String?): Boolean {
        val active = activeRadar(allBonded, chosenMac) ?: return true
        return !DeviceNameMatcher.isUnambiguousRadar(active.name)
    }

    /** Pin [radar] as this bike's. The only path that writes a pin. A
     *  different unit drops the stored firmware revision, which described the
     *  old one (`RadarSelectionPinTest`). One edit, so no `Prefs` snapshot
     *  pairs the new address with the old name
     *  (`RadarSelectionPinTest.pinning is one change`). */
    fun pin(prefs: Prefs, radar: BondedRadar) {
        prefs.setRadarPin(radar.mac, radar.name, keepFirmwareRev = radar.mac.equals(prefs.radarMac, ignoreCase = true))
    }

    /** A bonded radar candidate: its address + readable local name. */
    data class BondedRadar(val mac: String, val name: String)

    /** ALL bonded devices, regardless of name. Backs the "my radar isn't
     *  listed" escape hatch: a radar the name heuristic doesn't know can
     *  still be pinned, and a pinned MAC must count as "still bonded" in
     *  [shouldLinkRadar] even though its name never matched. Empty on any
     *  Bluetooth permission / adapter error, which the link path reads as
     *  "cannot tell" (`an empty bonded read never moves a running link`,
     *  `an empty bonded read with a pin links no other radar`). */
    @SuppressLint("MissingPermission")
    fun bondedDevices(ctx: Context): List<BondedRadar> = try {
        val mgr = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        mgr?.adapter?.bondedDevices.orEmpty().map { dev ->
            val n = try {
                dev.name
            } catch (_: Throwable) {
                null
            }
            BondedRadar(dev.address, n ?: dev.address)
        }
    } catch (_: Throwable) {
        emptyList()
    }

    /** [bondedDevices], and whether Bluetooth was on both before and after the
     *  read, without which an empty list says nothing: it can go off, or come
     *  on, as the list is read (`ReportGathererGrantsTest`,
     *  `DashcamSwitchOffServiceTest.bluetoothGoingOffAsThePairedListIsReadIsNotJournalledAsNotPaired`). */
    fun bondedDevicesAndRadio(ctx: Context): Pair<List<BondedRadar>, Boolean> {
        fun on() = runCatching { ctx.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled }.getOrNull() == true
        val onBefore = on()
        val listed = bondedDevices(ctx)
        return listed to (onBefore && on())
    }

    /** The addresses of ALL bonded devices, for the link gates that need no
     *  name ([mayStartLink], [shouldLinkRadar]). Empty on any Bluetooth
     *  permission or adapter error, as [bondedDevices] is, and never part of
     *  the list: the set is filled locally and a throw returns empty. */
    @SuppressLint("MissingPermission")
    fun bondedMacs(ctx: Context): Set<String> = try {
        val mgr = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        mgr?.adapter?.bondedDevices.orEmpty().mapTo(HashSet()) { it.address }
    } catch (_: Throwable) {
        emptySet()
    }

    /**
     * Whether [listed] is empty with Nearby devices denied, so the dashcam picker
     * and setup's pairing step ask for the permission instead of offering pairing
     * (`PairedListNearbyDeniedTest`). The permission decides, since a denied read
     * can be refused or empty. With Scan alone denied an empty list is real, and
     * they ask all the same. With the permission granted, setup's pairing step
     * deliberately reads Bluetooth off as none paired
     * (`setupReadsBluetoothOffAsNonePaired`); the picker says Bluetooth is off
     * (`thePickerSaysBluetoothIsOffRatherThanOfferingPairing`). The radar
     * screen keeps its own check: this one would offer pairing there on a
     * Scan-only denial with a watch paired.
     */
    fun nearbyDeniedHidesPairedList(ctx: Context, listed: List<*>): Boolean = listed.isEmpty() && Permissions.missingForService(ctx) == MissingPermission.NEARBY_DEVICES
}
