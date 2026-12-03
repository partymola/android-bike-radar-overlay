// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.access

/**
 * Who may read the radar stream, and who may act on the hardware.
 *
 * This is the seam between the cross-app IPC surface and the rider's consent.
 * The bound service asks; nothing in this file knows what binder is.
 *
 * A UID rather than a package, because [android.os.Binder.getCallingUid] is the
 * only caller identity a service can trust. Resolving it to a package, and
 * checking that package still carries the signing certificate the rider
 * approved, is this layer's job.
 */
interface RadarAccessGate {

    /** The target stream, battery level and connection state. */
    fun canRead(uid: Int): Boolean

    /** Tail-light mode and overlay visibility. Never implied by [canRead]. */
    fun canControl(uid: Int): Boolean
}

/**
 * The gate for a build with nothing to consult.
 *
 * [StoredRadarAccessGate] is the real one, over the rider's stored grants. This
 * denies by construction rather than behind a flag, because a placeholder
 * answering `true` would ship an ungated radar stream and read as finished
 * work.
 *
 * `RadarAccessGateStubTest` pins that it refuses, so replacing it at a call
 * site is a deliberate act rather than an edit that quietly opens the surface.
 */
object DeniedAccessGate : RadarAccessGate {
    override fun canRead(uid: Int): Boolean = false

    override fun canControl(uid: Int): Boolean = false
}

/**
 * Who is reading the stream right now, so the rider can see it.
 *
 * The bound service is the only thing that knows when a listener registers or
 * dies, and the foreground notification is the only place a rider looks during
 * a ride. This carries the first to the second. Reporting an empty set means
 * nothing is attached.
 *
 * Deliberately a set of package names rather than a count: naming the app that
 * is reading is actionable, "1 app is reading your radar" is not.
 */
interface RadarSharingReporter {

    fun onActiveConsumersChanged(packageNames: Set<String>)
}

/**
 * The reporter until the reading half lands. Drops what it is told.
 *
 * The ongoing notification already names any app HOLDING THE OVERLAY, which is
 * the case where the rider loses something and has to be told why. What is
 * still missing is the quieter one: an app reading the stream while the overlay
 * is up, where nothing on screen changes and only this would say so.
 *
 * Discarding is safe in a way that a permissive [DeniedAccessGate] would not
 * be: the cost is that the rider is not yet shown something, never that
 * something is allowed which should not be.
 */
object NoSharingReporter : RadarSharingReporter {
    override fun onActiveConsumersChanged(packageNames: Set<String>) = Unit
}

// The consent screen's wire, which a consumer copies, lives in
// RadarContract.Consent so that it travels under the permissive licence with
// the rest of the contract. Everything here stays GPL.
