// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/**
 * Selects which tier-raise ("escalation") beeps bypass the inter-beep
 * cooldown. A tier raise is genuinely new threat information (the closest
 * car got closer), unlike same-tier chatter; bypassing the cooldown fires
 * it the same frame instead of deferring it - which the cooldown can drop
 * entirely if the car overtakes before the cooldown expires. The per-tid
 * latch still suppresses same-tier re-fires under every mode, so this only
 * ever ADDS the escalation beep the cooldown would have dropped. [E1]
 *
 *  - [NONE]: pre-E1 behaviour - every beep, including a tier raise, waits
 *    out the (speed-aware) cooldown.
 *  - [ALL]: any tier raise on the closest track fires immediately.
 *  - [TOP_TIER]: only a raise INTO the near third (Beep 3, the imminent
 *    case) fires immediately; lower raises still respect the cooldown.
 */
enum class EscalationCooldownBypass { NONE, ALL, TOP_TIER }

/**
 * Which distance the awareness tiers are scored on.
 *
 *  - [TRUE_RANGE]: the hypotenuse of the target's along-axis distance and its
 *    lateral offset - how far the vehicle actually is from the rider.
 *  - [ALONG_AXIS]: the radar's rangeY alone, discarding lateral offset. A
 *    vehicle drawing abeam climbs the tiers under this as though it were
 *    closing.
 *
 * See [AlertDecider.alertDistanceM].
 */
enum class TierDistance { TRUE_RANGE, ALONG_AXIS }

/**
 * Whether the imminent-impact cue has to wait out the awareness-beep cooldown.
 *
 *  - [SHARED_WITH_BEEPS]: an urgent fire needs `minBeepGapMs` since the last
 *    audible cue of any kind, so an awareness beep can swallow it.
 *  - [EPISODE_ONLY]: the urgent fires on its own episode pacing alone.
 *
 * The two channels are meant to be separate: the awareness beeps say what is
 * around, the urgent cue says act now. Letting the first mute the second
 * inverts their priority.
 */
enum class UrgentCooldown { SHARED_WITH_BEEPS, EPISODE_ONLY }

/**
 * What the predicted-pass veto scores the vehicle against.
 *
 *  - [BIKE_ENVELOPE]: the closest the fitted path comes to the bike's
 *    centreline anywhere along the bike, from [AlertDecider.BIKE_AHEAD_OF_RADAR_M]
 *    in front of the radar to [AlertDecider.BIKE_BEHIND_RADAR_M] behind it.
 *  - [RADAR_POINT]: the fitted path's offset where it draws level with the
 *    RADAR, which is one point on a machine about 2.5 m long. Retained so a
 *    corpus replay can diff the two directly.
 *
 * The envelope makes the threshold a number a rider can reason about
 * ("do not warn me about anything that will clear my bike by 1.5 m") instead of
 * an offset from a sensor, which is what lets it be exposed in Settings.
 *
 * The capture log writes the scored quantity as `min_clearance=` under both,
 * which under [RADAR_POINT] is the radar-point offset rather than a minimum
 * over anything. No production caller selects [RADAR_POINT] - it is reachable
 * only from a test - so no capture log can hold one of its lines, and nothing
 * has to tell the two apart after a ride.
 */
enum class PassScoring { BIKE_ENVELOPE, RADAR_POINT }

/**
 * Pure-JVM alert decision engine. Fed one frame at a time, returns either a
 * `Beep(urgency)` to acknowledge a new threat or a closer-distance escalation,
 * a `Clear` chime when the road empties, or `None`.
 *
 * Beep count maps to the proximity of the **closest** car in the close zone:
 *   - urgency 1  : far third of the alert window (d > 2/3 alertMaxM)
 *   - urgency 2  : middle third
 *   - urgency 3  : near third (d <= 1/3 alertMaxM)
 *
 * `d` here is [alertDistanceM] - the target's TRUE range, not the
 * along-axis `distanceM` - so a vehicle drawing abeam no longer climbs
 * the tiers as though it were closing. Both the tier and the choice of
 * which vehicle the audio describes use it; everything else (close-set
 * entry, the all-clear, the urgent-impact gate) still reads
 * `distanceM`.
 *
 * Triggers (closest-only audio model: a beep tells the rider about
 * the *closest* threat only; piling on a beep for a track that
 * doesn't change "the closest is at tier N" information is the
 * cacophony pattern):
 *  - **Closest-tier rising edge.** A new track entering the close
 *    set is silent unless its arrival raises the *closest-urgency
 *    tier* above the highest tier we have audibly fired for on the
 *    new closest track. This is what hears the first car after an
 *    empty road; a new car arriving in front of the closest is heard
 *    under the next-car rule below.
 *  - **Escalation with per-track tier latch.** When the closest car
 *    crosses into a higher urgency bucket (further -> closer),
 *    re-beep at the new level — but only if we haven't already
 *    audibly fired for *that tid at that tier*. Intra-tier distance
 *    jitter (e.g. 11→9→11 m flapping the near-third boundary) does
 *    NOT re-fire. The tier-raise re-beep fires the SAME frame - it
 *    bypasses the beep cooldown ([escalationBypass]) so a fast
 *    closer's escalation is never swallowed by the window. [E1]
 *  - **The next car once the closest changes.** When a different car is
 *    the closest than on the previous frame (the previous one passed,
 *    faded, was docked or vetoed, or was overtaken behind the rider),
 *    that car beeps at its own tier unless it has already been heard at
 *    it (`a car overtaking the closest one behind the rider is heard at
 *    its band`); after a pass it beeps even then, since it is the car
 *    still behind (`after a pass the car behind is announced again though
 *    heard before`). Two cars swapping places are each heard once at a
 *    tier, through the latch. A new car entering further back than the
 *    closest is not the closest, so it stays silent.
 *  - **No lower count without a pass.** A beep's count is never below
 *    the highest one sounded since the last all-clear, pass, floor lapse
 *    or [reset] (an urgent counts as 3): a lower count about another car
 *    reads as the close car dropping back. A pass is the closest car
 *    drawing level with the rider (`isBehind`), or, while the rider is
 *    known to be moving, fading within [PASS_FADE_MAX_M] along the road;
 *    the rider can see that car, so after it the next car beeps at its
 *    own tier, a 2 after a 3 included. Another car drawing level is not
 *    a pass, nor is a fade at a stop or with no speed reading, nor a
 *    track the ghost filter ([BornCloseGate]) is still holding back. A
 *    drawing level or fade not taken as a pass is logged as
 *    `# gate pass-refused`, with why. A car that drew level is one pass
 *    while it stays on the track list, is not seen more than
 *    [PASS_FADE_MAX_M] back and sounds no cue of its own. Its going by
 *    again in that time is logged as `# gate pass-again` and changes
 *    nothing: the floor holds and the car behind is not announced again
 *    (`a car drawing level twice is one pass`, `a car heard behind still
 *    holds the band when the passed car draws level again`, `a passed car
 *    that is announced again passes again`). A beep the floor holds back is
 *    logged as `# gate step-down` and sounds once the car reaches the
 *    floor (`AlertDeciderPassHandoverTest`).
 *  - **The floor lapses where the rider's movement is unknown.** With no
 *    speed reading and no eBike data (as on the legacy stream without an
 *    eBike), no fade can be taken as a pass, and the legacy stream never
 *    reports a car level. So once no car heard at or above the floor, nor
 *    the trigger car of the last urgent, has been in the track list for
 *    [FLOOR_LAPSE_MS], the floor drops and the closest car beeps at its
 *    own tier unless already heard at it (`# gate floor-lapse`). If the
 *    car closest at the time faded within [PASS_FADE_MAX_M] after the last
 *    such car (heard at or above the floor, or the urgent's trigger car)
 *    left, or after the last beep, with the movement still unknown, the
 *    closest car beeps at the lapse even if heard at its own tier, as after
 *    a pass, though the fade itself is not one (`with no
 *    movement signal the car behind is announced again once the band lapses
 *    after the closest faded beside the rider`); the faded car need not be
 *    one that held the floor (`a fade beside the rider of a car held below
 *    the band counts for the lapse`). The line's `near_fade=` says whether
 *    such a fade was seen. Not for a ghost's fade (`a
 *    ghost the filter is holding back fading beside the rider does not
 *    announce a car heard before`), nor once the movement was known since
 *    the fade (`a fade beside the rider while their movement is known
 *    announces no one heard before when the band lapses later`). The time
 *    counts over frames: a gap between frames longer than
 *    [FRAME_GAP_MAX_MS] starts it again on the frame that ends it
 *    (`AlertDeciderFrameGapTest`). Never
 *    while such a car is still tracked, and never while the rider's
 *    movement is known, stopped included (`with the rider's movement
 *    known the band never lapses`, `with the rider known to be stopped
 *    the band never lapses`). A source that stamps no birth has a
 *    later car under the same tid taken for the one heard (`with no birth
 *    stamp a later car under the same track id is taken for the one heard`).
 *  - **Sustain debounce.** A track must be present in close for
 *    `sustainFrames` consecutive frames before it counts. Those are
 *    published frames, not radar reports: on a live V2 stream heartbeats
 *    and device-status frames republish a held track until the decoder
 *    prunes it ([RadarV2Decoder.STALE_MOVING_MS] for a moving one), so a
 *    target the radar reported once can still reach the count.
 *  - **Beep cooldown.** No two beeps within `minBeepGapMs`. Triggers
 *    in the cooldown window collapse into a single beep at the
 *    closest urgency *at the moment the cooldown expires* - except a
 *    strict tier raise, which bypasses the cooldown and fires the same
 *    frame ([escalationBypass]). The cooldown therefore now only
 *    gates same-tier re-statements and new lower-or-equal-tier entries.
 *  - **Clear chime.** Plays once when NO vehicle is physically present behind
 *    the rider in range (the raw radar read - any non-`isBehind` target within
 *    `alertMaxM`, INCLUDING alongside/parked-classified tracks, regardless of
 *    tid) AND that has held for [clearGraceMs] (different timbre, never
 *    overlaps a beep on the speaker; not gated by the beep cooldown). Gating
 *    the all-clear on RAW presence rather than the beep-path close set is
 *    deliberate: a matched-speed follower docked as `isAlongsideStationary`,
 *    or one that briefly drops and returns under a new tid, is still
 *    physically behind, so it must not produce a "road clear" chime. The grace
 *    also absorbs a single-frame dropout or boundary flap. A car genuinely
 *    leaving (overtake -> `isBehind`, or cornering / turning off) clears after
 *    the grace. The grace is counted over frames: a gap between frames
 *    longer than [FRAME_GAP_MAX_MS] reported nothing, so the grace
 *    starts again on the frame that ends it.
 *  - **Closing-speed ceiling.** Off unless the rider sets one (see
 *    [MIN_CLOSING_CEILING_MS] for the range and why there is no default).
 *    A target closing faster than it never enters the close set, so it can
 *    neither cue nor stand in front of a real car as "the closest"; it
 *    still counts as present for the Clear chime. A target beyond
 *    [RX_ABSURD_M] of raw lateral is treated the same way, except on a
 *    [Vehicle.lateralUnknown] frame.
 *  - **Close-set exit hysteresis (distance band).** A track enters the
 *    close set at `distanceM <= alertMaxM` but, once in, stays until
 *    `distanceM` exceeds `alertMaxM + alertMaxM/`[CLOSE_EXIT_HYSTERESIS_DIVISOR].
 *    Stops an edge-lingering car (decoded distance jittering e.g. 30<->31 m
 *    at alertMaxM=30) from flapping out of the set. Entry threshold is
 *    unchanged - no alerting for cars first seen beyond `alertMaxM`.
 *  - **Stationary suppress.** Once the rider has been at or below
 *    `stationaryMsThreshold` for at least `stationaryDwellMs` of
 *    elapsed (monotonic) time, Beep events are mapped to None. Clear still
 *    fires. Lets the rider sit at a traffic light without beep/clear
 *    loops from the queue of stopped cars behind them. Unlike the floor
 *    lapse, the dwell counts across a gap in the frames, deliberately: the
 *    frames either side both read the rider stopped, and starting it again
 *    would beep at a stop the speed still reports
 *    (`theStationaryDwellCountsAcrossAGapByDesign`). So does
 *    [URGENT_OVERRIDE_DWELL_MS] (`theUrgentMiniDwellCountsAcrossAGapByDesign`).
 *  - **Imminent-impact safety override.** While stationary-suppressed
 *    (and, via the low-speed extension below, while moving slowly), an
 *    [Event.UrgentApproach] (distinct audio) fires anyway when any
 *    close vehicle passes the **TTC gate**: TTC = `distanceM / closing`
 *    <= [TTC_GATE_SECONDS] AND closing >= [TTC_GATE_CLOSING_FLOOR_MS]
 *    AND `distanceM <= alertMaxM`. At every alert distance the Settings
 *    slider offers, that covers the whole near third at the floor
 *    speed on both paths (`a near-third car at the floor closing speed
 *    fires the urgent at every slider distance`).
 *    Catches a vehicle that isn't braking for the queue ahead - the
 *    only case where alerting a stopped rider is still useful (rider
 *    has a chance to dismount or move out of the line of impact).
 *    The closing-speed floor filters slow-queue traffic merging into
 *    a stopped rider, where the driver is clearly tracking and braking.
 *  - **Urgent lateral-plausibility gates.** The TTC gate is
 *    distance+closing only, which makes it blind to WHERE the car is
 *    heading: a rider stopped beside a live lane meets a stream of
 *    vehicles that each close fast and pass metres to the side, and a
 *    car on a parallel street can satisfy the TTC arithmetic from 30 m
 *    off-axis. Ride evidence (stopped on a multi-lane road): 27 urgent
 *    cues in ~65 s, every firing track ending as a side pass.
 *    Two vetoes, both failing OPEN (no/unreliable lateral data = fire):
 *      a) **off-axis veto** - a candidate whose raw lateral offset
 *         `|rangeXm|` exceeds [URGENT_LATERAL_MAX_M] on the firing frame
 *         is not an imminent-impact threat: rear-cone traffic that can
 *         reach the rider inside the <= 3 s TTC window cannot be two
 *         lanes off-axis. Kills crossing/parallel-street artefacts.
 *         Skipped when the frame is [Vehicle.lateralUnknown].
 *      b) **predicted-pass veto** - a straight least-squares fit of the
 *         track's measured (distance, rangeXm) history extrapolates its
 *         lateral offset at distance 0 (the pass point). When the fit is
 *         confident ([URGENT_PASS_FIT_MIN_POINTS]+ sightings spanning
 *         [URGENT_PASS_FIT_MIN_SPAN_M]+ of approach) and predicts
 *         the fitted line clears the bike's centreline by at least the
 *         rider's configured margin (default [DEFAULT_PASS_CLEARANCE_M])
 *         at its CLOSEST point along the bike, the car is committed to a
 *         side pass, not an impact line. A line predicted to cross the
 *         centreline anywhere along the bike scores zero and is never
 *         vetoed, whatever the margin. Scored across the whole machine rather than
 *         at the radar, because a converging vehicle reaches the front
 *         wheel first; see [PassScoring]. The newest
 *         [URGENT_PASS_RECENT_FIT_WINDOW] samples are judged first
 *         (swerve-reactive); the full retained history is the fallback
 *         when that window bunches at one distance, which is the normal
 *         geometry at the pass point. Because that wider window holds
 *         stale approach geometry, the fallback may veto ONLY where the
 *         newest measured sample is itself off-axis - otherwise a long
 *         next-lane approach would outvote the few fresh samples of a car
 *         swinging into the rider (see [predictedPassFit]).
 *    With the Experimental `urgentUnconfidentWaitEnabled` on, one failing-
 *    open case waits instead: a candidate with no confident fit whose newest
 *    measured sample is already [URGENT_PASS_LATERAL_MIN_M] or more to the
 *    side is held for up to [URGENT_UNCONFIDENT_WAIT_MS] for the fit to
 *    mature. Until an urgent sounds, its pacing bar is the episode's peak as
 *    it stood when the wait began, raised only by its own closing speed; no
 *    other car's check raises it, including those it shadowed while held.
 *    Off by default, and off it changes nothing.
 *  - **Urgent episode pacing.** The urgent cue repeats while an
 *    imminent condition is held (see the trigger-site comment for the
 *    alarm-standards rationale) - but a platoon released behind a
 *    stopped rider re-satisfies the gates with a NEW track every 1-3 s,
 *    which turns "repeat while held" into a continuous alarm. Fires
 *    within one episode (qualifying targets seen with gaps under
 *    [URGENT_EPISODE_GAP_MS]) are paced at [URGENT_EPISODE_REPEAT_MS]
 *    rather than the raw beep cooldown, EXCEPT when the trigger closes
 *    at least [URGENT_NEW_THREAT_CLOSING_DELTA_MS] faster than anything
 *    already observed this episode - genuinely new severity fires
 *    immediately (IEC 60601-1-8 "paused with new-condition override",
 *    the pattern the audio design already follows). The pacing never
 *    delays the first fire of an episode.
 *  - **Turn-aware clear deferral.** Cornering sweeps the
 *    radar's rear cone off every followed car, so mid-turn the stream
 *    reads empty while the road is not. While [TurnStateDecider] reports
 *    TURNING and a close episode is active, the all-clear is deferred for
 *    as long as TURNING lasts. TURNING gives way to HOLD usually at the end
 *    of the corner; [TurnStateDecider] names the residual cases where the
 *    bike can still be turning. If the road still reads empty then, the
 *    deferral extends once by an adaptive tail: the last-seen follower
 *    distance divided by rider speed, i.e. the time the car needs to
 *    traverse the same corner the rider just did, offset by its
 *    following distance (clamped to [TURN_TAIL_MIN_MS]..
 *    [TURN_TAIL_MAX_MS]). A car that fails to reappear within the tail
 *    has genuinely turned off, and the deferred Clear then fires after
 *    the normal grace. Beeps are NOT muted: when the radar re-finds the
 *    follower after the corner, the reacquisition beep fires - the
 *    rider wants the re-anchor. This deferral holds back only the
 *    all-clear; [BornCloseGate] discounts closing evidence mid-turn
 *    separately. A delayed all-clear is deliberately preferred over a
 *    false one.
 *  - **Low-speed urgent extension.** When `urgentLowSpeedEnabled`
 *    (Settings toggle, default on), the same override is also
 *    evaluated while the rider is MOVING at or below
 *    [URGENT_MOVING_MAX_KMH], with the closing floor raised to
 *    [URGENT_MOVING_CLOSING_FLOOR_MS]. The rider-speed gate
 *    is justified by relative-doppler semantics, not "escape options":
 *    decoded closing speed is measured relative to the rider, so the
 *    same floor means a much faster absolute vehicle when the rider is
 *    slow. At the stationary 6 m/s floor the moving extension also
 *    caught routine 35-45 km/h overtakes of a slow rider (corpus
 *    replay over 105 rides: ~1 extra urgent episode per ride);
 *    the 10 m/s moving floor keeps only the genuinely fast closers
 *    (~4-5 episodes/week) including the motivating
 *    decelerating-into-junction case.
 *
 * Threading: instances are not thread-safe; serialise calls (the radar
 * stream is naturally single-producer).
 */
class AlertDecider(
    private val sustainFrames: Int = 2,
    /** Minimum elapsed (monotonic) milliseconds between two audible beeps.
     *  The closest-only trigger rule already filters multi-track
     *  noise; this cooldown is for back-to-back triggers on the
     *  closest track itself (e.g. tier raise immediately after a
     *  new-entry fire). */
    private val minBeepGapMs: Long = 700,
    /** Rider's bike speed (m/s) at or below this counts as "stationary".
     *  0.5 m/s catches raw bytes 0..2 inclusive (0, 0.25, 0.5 m/s),
     *  matching the prior 2 km/h gate exactly. */
    private val stationaryMsThreshold: Float = STATIONARY_MS_THRESHOLD,
    /** Elapsed (monotonic) milliseconds the rider's bike speed must stay at or
     *  below [stationaryMsThreshold] continuously before Beep events
     *  get mapped to None. Long enough to skip rolling stops mid-turn,
     *  short enough to kick in at a normal traffic-light stop. */
    private val stationaryDwellMs: Long = 2_000L,
    /** Elapsed (monotonic) milliseconds that NO vehicle may be physically
     *  present behind the rider in range before a Clear chime fires. Presence
     *  is the raw radar read - any non-`isBehind` target within `alertMaxM`
     *  (plus the exit band), INCLUDING alongside/parked-classified tracks and
     *  regardless of track id - decoupled from the beep-path `close` set on
     *  purpose, so a matched-speed follower that gets docked as
     *  `isAlongsideStationary`, or one that briefly drops and returns under a
     *  new tid, cannot fire a false all-clear while it is still physically
     *  behind. The grace also absorbs a single-frame radar dropout / boundary
     *  flap. A genuine all-clear (the car overtakes -> `isBehind`, or corners /
     *  turns off and leaves the stream) waits at least this long, counted over
     *  radar frames: the decider runs on frames only, so a stream that goes
     *  quiet sounds none
     *  (`OverlayPipelineDrivingTest.theAllClearLandsOnAFrameNotOnTheTickBeforeIt`),
     *  and a gap between frames longer than [FRAME_GAP_MAX_MS] starts
     *  the wait again
     *  (`OverlayPipelineDrivingTest.aStallRestartsTheAllClearGraceOnTheFirstFrameAfterIt`). A
     *  delayed or absent all-clear is deliberately preferred over a false one,
     *  since a false all-clear tells the rider the road is clear while a car is
     *  still there. 2000 ms is the owner-chosen dwell; in the ride-capture
     *  replay it lowered the all-clear count (fewer false clears) with the
     *  imminent-impact cue tally unchanged. */
    private val clearGraceMs: Long = 2_000L,
    /** E1: which tier-raise beeps bypass the inter-beep cooldown and fire
     *  the same frame. See [EscalationCooldownBypass]. Default [ALL] - a
     *  corpus replay over 87 rides (345k frames) showed it recovers ~12
     *  cooldown-dropped escalations and advances ~54 by a median 0.6 s for
     *  only +9 net beeps; [NONE]/[TOP_TIER] are retained for re-validation. */
    private val escalationBypass: EscalationCooldownBypass = EscalationCooldownBypass.ALL,
    /** Which distance the awareness tiers are scored on. Default
     *  [TierDistance.TRUE_RANGE]; [TierDistance.ALONG_AXIS] is the shipped
     *  pre-change behaviour, retained so a corpus replay can diff the two
     *  event streams directly rather than by rebuilding an old tree. */
    private val tierDistance: TierDistance = TierDistance.TRUE_RANGE,
    /** Whether the imminent-impact cue waits out the awareness-beep cooldown.
     *  See [UrgentCooldown]. [UrgentCooldown.SHARED_WITH_BEEPS] is the shipped
     *  pre-change behaviour, retained for re-validation. */
    private val urgentCooldown: UrgentCooldown = UrgentCooldown.EPISODE_ONLY,
    /** What the predicted-pass veto scores against. See [PassScoring];
     *  [PassScoring.RADAR_POINT] is the pre-change behaviour, retained so the
     *  corpus can be replayed against both. */
    private val passScoring: PassScoring = PassScoring.BIKE_ENVELOPE,
    /** Diagnostic hook: invoked once per turn when the adaptive
     *  clear-deferral tail is anchored, with the computed tail length.
     *  The pipeline writes it to the capture log so every deferral is
     *  directly auditable post-ride instead of inferred from turn-state
     *  and alert lines. Fires at most once per corner (the anchor-once
     *  guard), so there is no flood risk. */
    private val onTurnDefer: (tailMs: Long) -> Unit = {},
    /** Diagnostic hook for the gate decisions, written to the capture log so
     *  they can be audited post-ride. Covers the born-close suppress and
     *  re-fire, a pass, a pass again and a pass refused, a beep held below the
     *  floor (`step-down`) or at a stop (`stationary`), the floor
     *  lapsing, the four urgent-pass verdicts, the unconfident wait's start
     *  and run-out, the fit expiry, a pending all-clear's grace restarted
     *  after a gap in the frames (`clear-restart`, with the gap), and the
     *  closing-speed ceiling and rx
     *  veto; those two mark a track's first excluded frame, not each
     *  silenced cue (see [ceilingLogged]), so the rest of an exclusion is
     *  recovered by replaying the capture's packets. A wait's run-out is
     *  logged only if the car is checked again, still qualifying with no
     *  confident fit, after the wait ends. A start with no run-out can
     *  therefore be a car that stopped qualifying, one a matured fit or a
     *  swing inside [URGENT_PASS_LATERAL_MIN_M] judged, or one never checked
     *  again behind a closer candidate; the urgent lines say which sounded.
     *
     *  Volume does not follow the frame rate, though the hook is reached on
     *  every frame: a pass-gate verdict is logged when it differs from the
     *  last one recorded for the track ([logPassGate]), the rest are deduped
     *  per track ([passGateOkLogged], [ceilingLogged], [rxVetoLogged],
     *  [unconfidentWaits]) and an expiry can
     *  fire once per fit because the fit is removed as it is reported. A
     *  pass, pass again or refused pass is logged once per closest car
     *  leaving, so a car flickering level writes one each time it does, a
     *  grace restart once per gap, on the frame that ends it
     *  (`a restart is logged once with the gap that caused it`), a
     *  floor lapse once per floor, and a step-down once per held trigger,
     *  so again each time a held car climbs a band short of the floor. A
     *  stationary hold is logged once per car and band at each stop, with
     *  the floor beside it, since a beep held there may also be one the
     *  floor would hold (`AlertDeciderStationaryHoldLogTest`). A track the
     *  ghost filter is still holding back is logged there too, and on moving
     *  off gives a `suppress` line rather than a beep (`a track the ghost
     *  filter holds is logged at the stop and suppressed on moving off`). */
    private val onGateEvent: (String) -> Unit = {},
    /** Closing-evidence admission for born-close tracks (the ghost-beep
     *  filter's state machine); injectable for tests. */
    private val bornCloseGate: BornCloseGate = BornCloseGate(),
) {

    sealed class Event {
        /** [count] is the urgency tier of the closest stable target, 1 to 3
         *  outward-in. It is the whole cue: tiers are told apart by pulse
         *  count, never by pitch. */
        data class Beep(val count: Int) : Event()
        object Clear : Event()

        /** Imminent-impact override: the rider is stopped - or, with the
         *  low-speed extension on, still moving at or below
         *  [URGENT_MOVING_MAX_KMH] - AND a close vehicle passes the TTC
         *  gate (TTC <= [TTC_GATE_SECONDS] + closing >=
         *  [TTC_GATE_CLOSING_FLOOR_MS]); moving fires demand
         *  [URGENT_MOVING_CLOSING_FLOOR_MS]. Audible regardless of the
         *  suppress dwell; the audio is intentionally distinct from a
         *  normal Beep so the rider knows this is the impact-warning case.
         *  See the class KDoc for the full gate semantics.
         *  `viaMovingPath` records which path opened it - the
         *  low-speed moving extension vs the stationary path - so the
         *  capture log can attribute each fire for threshold tuning;
         *  the audio cue is identical either way. The `trigger*` fields
         *  carry the vehicle that actually opened the gate: the closest
         *  frame vehicle a capture log records is often a different,
         *  slower car, which made field urgents unauditable - a hidden
         *  fast closer and a false positive looked identical. */
        data class UrgentApproach(
            val viaMovingPath: Boolean = false,
            val triggerTid: Int = -1,
            val triggerDistanceM: Int = -1,
            val triggerClosingMs: Float = 0f,
            val triggerRangeXm: Float = 0f,
        ) : Event()
        object None : Event()
    }

    private val consecutiveClose = HashMap<Int, Int>()

    /** Grace-frame hysteresis state: tid -> consecutive frames the track has
     *  been ABSENT from the close set since it was last seen. A track that has
     *  ALREADY reached [sustainFrames] survives a single missed frame (one
     *  dropped BLE notification) with its [consecutiveClose] counter intact, so
     *  it fires immediately on its return frame; [GRACE_MISS_FRAMES] consecutive
     *  misses reset it. A sub-sustain track is NOT preserved - it resets the
     *  moment it leaves - so an alternating/flickering track never accrues to a
     *  beep (preserving the anti-flicker guard). Without the stable-track grace,
     *  one missed notification re-armed the sustain and delayed a deserved tier
     *  fire by ~one frame (~200 ms) - measured on 24/115 capture replays of
     *  edge-flickering vehicles. [W8] */
    private val framesSinceLastSeen = HashMap<Int, Int>()
    private var prevStableClose: Set<Int> = emptySet()
    private var prevClosestUrgency: Int = 0
    private var lastBeepAtMs: Long = Long.MIN_VALUE / 2 // guarantees first beep fires
    private var beepPending: Boolean = false

    /** Clear-grace state: whether a Clear is deferred pending the
     *  [clearGraceMs] dwell with no vehicle physically present behind, and
     *  when the dwell began: when "behind is empty" started, or the frame
     *  that ended a gap longer than [FRAME_GAP_MAX_MS]. */
    private var clearPending: Boolean = false
    private var clearPendingSinceMs: Long = 0L

    /** `nowMs` of the previous [decide] call. */
    private var lastDecideAtMs: Long = 0L

    /** True once a stable-close track has been confirmed during the current
     *  approach episode; reset when the Clear finally fires. Needed because a
     *  matched-speed follower docked as `isAlongsideStationary` keeps
     *  `stableClose` (and hence `prevStableClose`) empty for many frames while
     *  it is still physically behind, so the "arm the Clear" edge cannot rely
     *  on `prevStableClose` being non-empty at the moment the car finally
     *  leaves. This latch survives the docked window so the all-clear still
     *  fires once the car is truly gone. */
    private var closeEpisodeActive: Boolean = false

    /** Raw in-front, in-range track ids from the previous frame (post
     *  distance-exit-band, before the closing-speed ceiling and the
     *  lateral-absurdity veto), used to apply the band's exit hysteresis. */
    private var prevCloseRaw: Set<Int> = emptySet()

    /** Raw behind-in-range track ids from the previous frame (non-`isBehind`,
     *  within `alertMaxM` + exit band, alongside INCLUDED), used to apply the
     *  exit-band hysteresis to the raw-presence gate that drives the Clear. */
    private var prevBehindRaw: Set<Int> = emptySet()

    /**
     * The vehicle the last [decide] call scored the awareness tier on, and its
     * [alertDistanceM].
     *
     * Exposed so the capture log can attribute a fired cue to the track that
     * actually set it. The log's `frame_closest_*` fields are the nearest car
     * by along-axis distance, which since tiers moved to true range is no
     * longer necessarily the same vehicle - and the case where they diverge is
     * exactly the off-axis one worth reviewing after a ride. Without this a
     * tier decision is unauditable precisely when it matters.
     *
     * Read contract: valid only for the event returned by the [decide] call
     * that set them, read on the same thread before another [decide] runs.
     * Every path through [decide] assigns both, so they cannot carry a
     * previous frame's values, but they are not live state and nothing else
     * should treat them as such.
     */
    internal var lastTierTrigger: Vehicle? = null
        private set

    internal var lastTierDistanceM: Float = -1f
        private set

    /** The rule that armed the beep the last [decide] call returned, for the
     *  capture log's `cue_rule=`: `new_entry`, `escalation`, `handover` (the
     *  closest car changed), `refire` (the born-close gate let a car
     *  through), `floor_lapse` (the floor lapsed, see [FLOOR_LAPSE_MS]) or
     *  `urgent` (armed by an urgent that did not sound, which only
     *  [UrgentCooldown.SHARED_WITH_BEEPS] allows). Null on
     *  any other event; same read contract as
     *  [lastTierTrigger]. */
    internal var lastBeepRule: String? = null
        private set

    /** The rule that last set [beepPending], kept until the beep sounds. */
    private var pendingRule: String = ""

    /**
     * Per-car tier latch - tid -> the birth and the urgency tier we have
     * *audibly* fired for during this approach episode.
     *
     * Used by the new-entry, escalation and next-car gates to suppress
     * same-tier re-fires. Once we've played a Beep(N) attributable to a
     * car, subsequent frames where it is still the closest at tier N (or
     * lower) are silent. A re-fire requires one of:
     *   - a true tier raise above the latched tier for that car;
     *   - a pass, or a floor lapse after the closest car faded beside the
     *     rider ([lapseAfterNearFade]), either of which announces the car
     *     behind at its tier though heard;
     *   - the all-clear (Clear), which clears this map.
     *
     * Keyed by birth as well as tid, so a recycled tid is a new car and is
     * heard (`a recycled track id is a new car`); a track with no birth
     * stamp (a synthetic source) is keyed by tid alone.
     *
     * De-escalation does not rearm the latch: a car that drops a full
     * tier and climbs back to N stays silent. `a spike after the top
     * tier has fired stays silent on recovery` pins it. (The born-close
     * gate's admission refire also removes a tid's entry, but a gated
     * track never fired audibly, so that path cannot unlatch a beep
     * the rider actually heard.)
     */
    private val firedTier = HashMap<Int, Pair<Long, Int>>()

    private fun firedTierOf(v: Vehicle): Int = firedTier[v.id]?.takeIf { it.first == v.bornAtMs }?.second ?: 0

    /** The closest car on the previous frame, by (tid, birth), and its
     *  along-road distance: what the next-car and pass rules compare
     *  against. Null when no stable car was close. */
    private var prevClosestKey: Pair<Int, Long>? = null
    private var prevClosestDistanceM: Int = Int.MAX_VALUE

    /** Whether that car was a track the ghost filter was holding back, which
     *  may be no car at all, so it cannot pass the rider. */
    private var prevClosestGhost: Boolean = false

    /** The closest cars whose drawing level was taken as a pass, by (tid,
     *  birth). One leaves once it is seen further back than
     *  [PASS_FADE_MAX_M], sounds a beep or an urgent, or drops off the track
     *  list. Until then its going by again is not a pass: a car level with
     *  the rider can read as behind them and level by turns (`a car drawing
     *  level twice is one pass`, `each of two cars that passed is one pass`,
     *  `a passed car that is announced again passes again`). */
    private val passedCars = HashSet<Pair<Int, Long>>()

    /** Highest count sounded since the last all-clear, pass, floor lapse or
     *  [reset], an urgent counting as 3. A closest-car beep below it is
     *  held back. */
    private var stepFloor: Int = 0

    /** The trigger car of the last urgent since the all-clear, by (tid,
     *  birth). An urgent writes no latch, so this is what lets that car hold
     *  off the floor lapse while it is tracked; cleared with the latches. */
    private var urgentFloorCar: Pair<Int, Long>? = null

    /** When a car heard at or above [stepFloor], or [urgentFloorCar], was
     *  last in the track list, a beep or an urgent last sounded, or a gap
     *  longer than [FRAME_GAP_MAX_MS] ended: what [FLOOR_LAPSE_MS] is timed
     *  from. */
    private var floorSeenAtMs: Long = 0L

    /** Whether the closest car has faded within [PASS_FADE_MAX_M] since a car
     *  last held the floor or a beep last sounded, with no movement signal
     *  since. If so, the floor lapse announces the closest car even if it was
     *  heard at its tier. */
    private var lapseAfterNearFade: Boolean = false

    /** Distance (m) of the closest vehicle physically behind on the most
     *  recent frame where any was present. Sizes the post-turn clear-
     *  deferral tail: the follower's catch-up time is its following
     *  distance over the rider's speed. Refreshed every behind-present
     *  frame, so at the moment the turn blacks the stream out it holds
     *  the followed car's last-seen distance. */
    private var lastBehindDistanceM: Int = 0

    /** Monotonic deadline (ms) until which the pending all-clear stays
     *  deferred after a turn - the adaptive tail anchored once per turn
     *  on the first HOLD frame with the road still reading empty.
     *  [Long.MIN_VALUE] = no tail active. Reset whenever a vehicle is
     *  present behind (the follower reappeared; normal clear semantics
     *  resume), when the deferred Clear finally fires, and on [reset]. */
    private var turnDeferUntilMs: Long = Long.MIN_VALUE

    /** Monotonic (elapsedRealtime) ms of the most recent `decide()` call in which the rider
     *  was NOT at or below [stationaryMsThreshold]. Compared against
     *  `nowMs` each call to decide whether the stationary dwell has been
     *  satisfied. [NOT_INITIALIZED] until the first call of this session. */
    private var lastNotStationaryAtMs: Long = NOT_INITIALIZED

    /** (tid, birth, band) of every beep logged as held during the current stop.
     *  Cleared on any frame the rider is not stationary, which with a positive
     *  [stationaryDwellMs] includes the first after [reset]. */
    private val stationaryHoldsLogged = HashSet<Triple<Int, Long, Int>>()

    /** One (monotonic ms, distanceM, rangeXm) sighting for the
     *  predicted-pass veto's per-track fit. */
    private data class LateralSample(val atMs: Long, val distanceM: Int, val rangeXm: Float)

    /** tid -> recent lateral sightings, newest last, used by the
     *  predicted-pass veto. Appended for every non-`isBehind`,
     *  non-[Vehicle.lateralUnknown] sighting each frame, capped at
     *  [URGENT_PASS_HISTORY_MAX] samples. A gap longer than
     *  [URGENT_PASS_HISTORY_RESET_MS] clears the deque before appending:
     *  radar tids are recycled, and a stale run bleeding into a new car's
     *  fit would corrupt the extrapolation. Entries idle past the reset
     *  window are dropped wholesale each frame for the same reason. */
    private val lateralHistory = HashMap<Int, ArrayDeque<LateralSample>>()

    /** tid -> when the track was last PRESENT in a frame, measured lateral or
     *  not. This is what [lateralHistory]'s lifetime is counted from, and the
     *  distinction is load-bearing: the radar stops reporting lateral for a
     *  track it is still reporting, and those runs routinely outlast
     *  [URGENT_PASS_HISTORY_RESET_MS]. Counted from the newest measured SAMPLE
     *  instead, a live track's history expires under it and the predicted-pass
     *  veto fails open on a candidate it had already judged a wide pass -
     *  `AlertDeciderPassHistoryLifetimeTest` pins both exits. `isBehind` frames
     *  do not refresh it: those tracks are past the rider and their history is
     *  no longer evidence about anything. */
    private val lastSightingMs = HashMap<Int, Long>()

    /** tid -> the [Vehicle.bornAtMs] the stored history was collected under.
     *  Presence alone cannot separate a recycled id from a continuing track:
     *  the decoder prunes a moving track after its own short stale window, so
     *  the next car can take the id well inside the presence window and be
     *  judged on the previous car's geometry. The birth stamp separates them
     *  exactly, and the decoder already carries it. */
    private val historyBornAtMs = HashMap<Int, Long>()

    /** tid -> the last pass-gate VERDICT recorded for that track (a coarse
     *  tag, never the formatted line: see [logPassGate]). The gate is
     *  evaluated inside the urgent-candidate search on every frame, so only
     *  a CHANGE in its verdict is worth writing to the capture log. Bounded
     *  by the radar's single-byte tid space, cleared in [reset], and pruned
     *  with [lateralHistory], whose lifetime it shadows. */
    private val passGateLogged = HashMap<Int, String>()

    /** tid -> fit windows whose confident-PASS verdict has been recorded.
     *  Deliberately NOT routed through [passGateLogged], which holds one
     *  verdict per track: a fit hovering at the margin would then alternate
     *  pass/veto and emit a line per transition, and because that slot is
     *  shared it would also re-arm the off-axis and corroboration verdicts,
     *  which are deduped today. Kept separate, the pass verdict costs one
     *  line per track per fit window, and a pass cannot re-arm any of the
     *  three - the pass path never writes [passGateLogged] at all. The veto
     *  half of that is pinned by "a fit oscillating across the margin does
     *  not log once a crossing", which would see two veto lines if a pass
     *  reset the slot; the off-axis and corroboration halves hold by the
     *  same construction but have no test, because a track cannot be both
     *  inside the margin and beyond the off-axis bar on one frame. Pruned
     *  wherever [passGateLogged] is, which is [reset] plus every prune inside
     *  [updateLateralHistory]. */
    private val passGateOkLogged = HashMap<Int, MutableSet<String>>()

    /** tid -> the [Vehicle.bornAtMs] of the track whose closing-ceiling
     *  silencing has been logged, so each track is logged once and a recycled
     *  tid (a new birth) is logged again. Bounded by the single-byte tid
     *  space; cleared in [reset]. So a ceiling line marks a track's FIRST
     *  over-ceiling frame in range, whether or not it would have cued; it is
     *  not a count of silenced cues or frames. */
    private val ceilingLogged = HashMap<Int, Long>()

    /** As [ceilingLogged], for the lateral-absurdity veto ([RX_ABSURD_M]): a
     *  line marks a track's first off-road frame in range, whether or not it
     *  would have cued. */
    private val rxVetoLogged = HashMap<Int, Long>()

    /** Monotonic ms an urgent-QUALIFYING target (the TTC gate and the
     *  lateral vetoes passed) was last present. Two qualifying
     *  sightings closer together than [URGENT_EPISODE_GAP_MS] belong to
     *  the same urgent episode; a longer quiet gap starts a fresh one. */
    private var urgentLastQualifyingSeenMs: Long = NOT_INITIALIZED

    /** Monotonic ms of the last audible [Event.UrgentApproach], paced by
     *  [URGENT_EPISODE_REPEAT_MS] within an episode. Independent of
     *  [lastBeepAtMs], which every beep flavour shares. */
    private var urgentLastFireMs: Long = NOT_INITIALIZED

    /** Fastest closing speed (m/s, positive) among this episode's
     *  triggering candidates at their fire/suppress checks. A new
     *  candidate must beat it by [URGENT_NEW_THREAT_CLOSING_DELTA_MS] to
     *  bypass the episode pacing; a car released from the unconfident wait
     *  is judged against its own bar instead (see [UnconfidentWait]). */
    private var urgentEpisodePeakClosing: Float = 0f

    /** True once this episode has produced an audible urgent fire; until
     *  then the pacing does not apply (it never delays the first
     *  warning). */
    private var urgentFiredThisEpisode: Boolean = false

    /** One track birth's unconfident wait: when it began, the car's own
     *  pacing bar (the episode's closing peak when the wait began, raised by
     *  the car's own checks since), and whether its run-out has been logged. */
    private class UnconfidentWait(
        val bornAtMs: Long,
        val sinceMs: Long,
        var peakClosing: Float,
        var overLogged: Boolean = false,
    )

    /** tid -> the wait of the birth last held there, until [reset] or a new
     *  birth under the same tid, so a birth waits once
     *  (`a track is waited once in its life`). A pause resets the decider
     *  every frame, so a birth waits again after one (`reset clears the
     *  wait`). Bounded by the tid space like [ceilingLogged]. Written only
     *  with the wait switched on. */
    private val unconfidentWaits = HashMap<Int, UnconfidentWait>()

    fun decide(
        vehicles: List<Vehicle>,
        /** Alert distance (m): the far edge of the tiers and the TTC gate's
         *  distance ceiling. NOT clamped here - [data.Prefs] is the only
         *  production source and clamps to
         *  [data.Prefs.MIN_ALERT_MAX_DISTANCE_M]..[data.Prefs.MAX_ALERT_MAX_DISTANCE_M]
         *  on both read and write. The urgent's near-third coverage is pinned
         *  across that range only (`a near-third car at the floor closing
         *  speed fires the urgent at every slider distance`). */
        alertMaxM: Int,
        nowMs: Long,
        bikeSpeedMs: Float? = null,
        bikeNotDriving: Boolean? = null,
        urgentLowSpeedEnabled: Boolean = true,
        /** Experimental: hold an urgent candidate with no confident fit that
         *  is already off to one side, see [URGENT_UNCONFIDENT_WAIT_MS]. */
        urgentUnconfidentWaitEnabled: Boolean = false,
        turnState: TurnStateDecider.State = TurnStateDecider.State.IDLE,
        /** Clearance the predicted pass must keep, in metres from the bike's
         *  centreline. NOT clamped here - [data.Prefs] is the only production
         *  source and clamps to [MIN_PASS_CLEARANCE_M]..[MAX_PASS_CLEARANCE_M]
         *  on both read and write. A value below that range only widens the
         *  veto; a predicted hit still fires at any margin. */
        passClearanceM: Float = DEFAULT_PASS_CLEARANCE_M,
        /** Closing speed (m/s) above which a target gets no cue, or null for
         *  no limit, the default (see [MIN_CLOSING_CEILING_MS]). Not clamped
         *  here: [data.Prefs] is the only production source. Zero or below
         *  reads as no limit, so such a value lets every cue through rather
         *  than silencing them. */
        closingCeilingMs: Float? = null,
    ): Event {
        // Rider-stationary gate. Track when the rider was last observed NOT
        // stationary; once that was more than stationaryDwellMs ago, Beep
        // events get mapped to None (Clear still fires). On the very first
        // call we initialise lastNotStationaryAtMs to nowMs so the dwell is
        // measured from now, not from zero.
        //
        // Stationary signal precedence: when the eBike snapshot reports
        // `bike_not_driving` (Bosch eBike wheel-speed ground truth), it
        // wins outright; the wheel sensor is sub-second and faster than
        // the radar's own bike-speed field. Radar-reported `bikeSpeedMs`
        // (from the V2 device-status frame) is the fallback when eBike
        // is absent (no eBike, flag off, pre-bond, or Flow quiet past
        // EBikeSnapshotCoordinator.ALERT_FRESH_MS). Both null = no
        // signal, treated as "not below" so the dwell never triggers.
        val isBelowThreshold = when {
            bikeNotDriving != null -> bikeNotDriving
            else -> bikeSpeedMs != null && bikeSpeedMs <= stationaryMsThreshold
        }
        if (lastNotStationaryAtMs == NOT_INITIALIZED || !isBelowThreshold) {
            lastNotStationaryAtMs = nowMs
        }
        val timeBelowStationaryMs = nowMs - lastNotStationaryAtMs
        val riderStationary = timeBelowStationaryMs >= stationaryDwellMs
        if (!riderStationary) stationaryHoldsLogged.clear()
        // Short mini-dwell for the imminent-impact override (below).
        // The 2 s `stationaryDwellMs` exists to skip rolling stops
        // mid-turn for the ordinary-Beep suppress path; the override
        // is much narrower (closing ≥ 6 m/s AND TTC ≤ 3 s) and doesn't
        // need the same protection. 500 ms is long enough
        // to absorb single-frame radar speed noise and 200-400 ms
        // mid-turn speed dips, short enough that a rider decelerating
        // into a junction with a closing vehicle gets the urgent tone
        // well within the time-to-collision window.
        val riderBelowStationaryForUrgent =
            timeBelowStationaryMs >= URGENT_OVERRIDE_DWELL_MS

        // Skip alongside-stationary tracks (parked car / queued traffic next
        // to a crawling rider). The decoder gates these on rider speed +
        // dwell time + zero closing speed, so they are by construction
        // not threats - beeping for them would be the audio equivalent of
        // the chevron-overlap problem the visual dock was added to fix.
        //
        // Exit hysteresis on the distance gate: a track enters the close set
        // at distanceM <= alertMaxM, but once in stays until distanceM
        // exceeds alertMaxM + band. Stops a car lingering at the alertMaxM
        // edge (decoded distance jittering across the boundary) from
        // flapping out and firing a premature Clear. Entry is unchanged.
        val rangeBand = alertMaxM / CLOSE_EXIT_HYSTERESIS_DIVISOR
        val inRange = vehicles.filter {
            if (it.isBehind || it.isAlongsideStationary) return@filter false
            it.distanceM in 0..alertMaxM ||
                (it.id in prevCloseRaw && it.distanceM in 0..(alertMaxM + rangeBand))
        }
        // Closing-speed ceiling, applied HERE rather than where a cue is
        // emitted: the audio voices only the closest target, so a phantom left
        // in the running would take that place and the real car behind it
        // would go unheard. Judged per frame, never latched per track, so a
        // spiked reading does not silence a real car for the rest of its
        // approach; a track not yet past `sustainFrames` does restart its
        // count. The exit band and the presence gate below both ignore it.
        // The lateral-absurdity veto ([RX_ABSURD_M]) is applied here for the
        // same reason and on the same terms (AlertDeciderGhostGateTest, "an
        // off-road target closer than a real car changes nothing about the
        // real car's beeps"), except that it fails open on a lateral-unknown
        // frame.
        val ceiling = closingCeilingMs?.takeIf { it > 0f }
        val (overCeiling, underCeiling) = inRange.partition { ceiling != null && -it.speedMs > ceiling }
        for (v in overCeiling) {
            if (ceilingLogged.put(v.id, v.bornAtMs) != v.bornAtMs) {
                onGateEvent("# gate ceiling tid=${v.id} closing=${-v.speedMs} d=${v.distanceM} ceiling=$ceiling")
            }
        }
        val (offRoad, close) = underCeiling.partition { !it.lateralUnknown && abs(it.rangeXmRaw) > RX_ABSURD_M }
        for (v in offRoad) {
            if (rxVetoLogged.put(v.id, v.bornAtMs) != v.bornAtMs) {
                onGateEvent("# gate rx-veto tid=${v.id} d=${v.distanceM} raw_rx=${v.rangeXmRaw}")
            }
        }
        val currentCloseTids = close.mapTo(HashSet()) { it.id }

        // Raw physical-presence gate for the all-clear, decoupled from the
        // beep-path `close` set above. A non-isBehind target within range -
        // INCLUDING one docked as isAlongsideStationary, and regardless of tid
        // - means a car is still physically behind, so the road is NOT clear.
        // Mirrors inRange's range + exit-band test but drops only the isBehind
        // exclusion (alongside is kept), with its own prev set so an alongside
        // car lingering at the band edge still gets the hysteresis.
        val behindPresentVehicles = vehicles.filter {
            if (it.isBehind) return@filter false
            it.distanceM in 0..alertMaxM ||
                (it.id in prevBehindRaw && it.distanceM in 0..(alertMaxM + rangeBand))
        }
        val behindPresent = behindPresentVehicles.isNotEmpty()
        val behindPresentTids = behindPresentVehicles.mapTo(HashSet()) { it.id }

        // Update consecutive-frame counters with grace-frame hysteresis. A tid
        // seen this frame increments its sustain counter and resets its miss
        // count. A tid that is absent this frame but has ALREADY reached
        // [sustainFrames] keeps its counter across fewer than [GRACE_MISS_FRAMES]
        // consecutive misses, so a stable edge-track that drops a single BLE
        // notification fires immediately on its return frame instead of
        // re-arming the sustain. A still-building (sub-sustain) tid resets the
        // moment it leaves, so an alternating/flickering track can never
        // accumulate to a beep. Only the stable case is preserved on purpose:
        // grace must help a confirmed track survive a blip, never let noise
        // climb to the sustain threshold. [W8]
        val updated = HashMap<Int, Int>()
        val updatedMisses = HashMap<Int, Int>()
        for (tid in currentCloseTids) {
            updated[tid] = (consecutiveClose[tid] ?: 0) + 1
        }
        for ((tid, count) in consecutiveClose) {
            if (tid in currentCloseTids) continue
            if (count < sustainFrames) continue // sub-sustain: reset on the gap (no flicker accrual)
            val misses = (framesSinceLastSeen[tid] ?: 0) + 1
            if (misses < GRACE_MISS_FRAMES) {
                updated[tid] = count
                updatedMisses[tid] = misses
            }
        }
        consecutiveClose.clear()
        consecutiveClose.putAll(updated)
        framesSinceLastSeen.clear()
        framesSinceLastSeen.putAll(updatedMisses)

        val stableClose = close.filter { (consecutiveClose[it.id] ?: 0) >= sustainFrames }
        val stableTids = stableClose.mapTo(HashSet()) { it.id }
        // Selection and scoring must use the SAME distance. Picking the
        // closest by rangeY while tiering on true range lets an off-axis
        // track mask a real one: a ghost at ry 8 / rx 9 wins `minByOrNull`
        // over a car dead behind at ry 9.5, then scores tier 2 on its 12.0 m
        // true range - and because audio voices the closest vehicle only, the
        // real car's tier-3 escalation never sounds.
        val closestVehicle = stableClose.minByOrNull { alertDistanceM(it) }
        val closestUrgency = closestVehicle
            ?.let { urgencyFor(alertDistanceM(it), alertMaxM) }
            ?: 0
        lastTierTrigger = closestVehicle
        lastTierDistanceM = closestVehicle?.let { alertDistanceM(it) } ?: -1f
        lastBeepRule = null

        // Ghost-beep filter: tier Beeps whose trigger track was BORN inside
        // [BornCloseGate.BORN_CLOSE_MAX_M] stay silent until the track shows
        // closing evidence ([BornCloseGate] admission paths; the veto site is
        // below). Beep-path ONLY by construction: the all-clear presence
        // gate, urgent evaluation, sustain counters, and the overlay never
        // see the gate.
        //
        // This block accrues closing evidence for born-close tracks and
        // re-arms the beep path for any track admitted this frame whose cue
        // was previously silenced - the "car finally started closing" beep,
        // delivered at the track's CURRENT tier through the normal emission
        // machinery (cooldown and stationary gates still apply).
        for (tid in bornCloseGate.update(vehicles, turnState, nowMs)) {
            if (tid !in stableTids) continue
            firedTier.remove(tid)
            beepPending = true
            pendingRule = "refire"
            onGateEvent("# gate refire tid=$tid")
        }

        val newEntries = stableTids - prevStableClose

        // A pass: the closest car draws level with the rider, or, while the
        // rider is known to be moving, fades right beside them (the radar
        // often drops a car as it draws level). The rider can see that car,
        // so it lifts the floor and the next car is heard at its own tier.
        // Another car drawing level says nothing about the one heard, a fade
        // at a stop, or with no speed reading, may be a car behind going
        // quiet, and a track the ghost filter is still holding back may be no
        // car at all. Evaluated before the triggers, so the next car's cue
        // sees the lifted floor.
        val prevKey = prevClosestKey
        val prevClosestNow = prevKey?.let { (id, born) -> vehicles.firstOrNull { it.id == id && it.bornAtMs == born } }
        val riderMoving: Boolean? = bikeNotDriving?.not() ?: bikeSpeedMs?.let { it > stationaryMsThreshold }
        val prevClosestFaded = prevKey != null && prevClosestNow == null
        val prevClosestLevel = prevClosestNow?.isBehind == true
        for (v in vehicles) {
            if (!v.isBehind && v.distanceM > PASS_FADE_MAX_M) passedCars.remove(v.id to v.bornAtMs)
        }
        val wentBy = !prevClosestGhost &&
            (
                prevClosestLevel ||
                    (prevClosestFaded && prevClosestDistanceM <= PASS_FADE_MAX_M && riderMoving == true)
                )
        val passed = wentBy && prevKey !in passedCars
        val via = if (prevClosestLevel) "behind" else "fade"
        if ((prevClosestFaded || prevClosestLevel) && !wentBy) {
            onGateEvent(
                "# gate pass-refused tid=${prevKey.first} via=$via d=$prevClosestDistanceM" +
                    " moving=${riderMoving ?: "unknown"} ghost=$prevClosestGhost",
            )
        }
        if (wentBy) {
            val kind = if (passed) "pass" else "pass-again"
            onGateEvent("# gate $kind tid=${prevKey.first} via=$via d=$prevClosestDistanceM floor_was=$stepFloor")
            if (passed) stepFloor = 0
            if (prevClosestLevel) passedCars += prevKey
        }
        passedCars.retainAll { (id, born) -> vehicles.any { it.id == id && it.bornAtMs == born } }

        // With no movement signal no fade can be taken as a pass, so the
        // floor lapses once no car heard at or above it, nor the urgent's
        // trigger car, has been in the track list for FLOOR_LAPSE_MS of
        // frames, and the closest car is heard at its own tier unless already
        // heard at it, or even then if the closest car faded beside the rider
        // meanwhile. A gap in the frames reported nothing, so the frame that
        // ends it starts the count again.
        val gapEnded = nowMs - lastDecideAtMs > FRAME_GAP_MAX_MS
        val urgentCar = urgentFloorCar
        val floorCarTracked = vehicles.any {
            firedTierOf(it) >= stepFloor || (it.id == urgentCar?.first && it.bornAtMs == urgentCar.second)
        }
        if (gapEnded || floorCarTracked) floorSeenAtMs = nowMs
        if (floorCarTracked || riderMoving != null) {
            lapseAfterNearFade = false
        } else if (prevClosestFaded && !prevClosestGhost && prevClosestDistanceM <= PASS_FADE_MAX_M) {
            lapseAfterNearFade = true
        }
        if (stepFloor > 0 && riderMoving == null && nowMs - floorSeenAtMs >= FLOOR_LAPSE_MS) {
            val armed = closestVehicle != null &&
                (lapseAfterNearFade || closestUrgency > firedTierOf(closestVehicle))
            onGateEvent(
                "# gate floor-lapse floor=$stepFloor after_ms=${nowMs - floorSeenAtMs}" +
                    " near_fade=$lapseAfterNearFade armed=$armed",
            )
            stepFloor = 0
            if (armed) {
                beepPending = true
                pendingRule = "floor_lapse"
            }
        }

        // Trigger gate. Audio describes the closest threat only; a car
        // entering further back than the closest is silent.
        //
        //   Closest-tier rising edge: a new track entering the close
        //     set fires only if its arrival raises the closest-urgency
        //     tier above what we have already audibly fired for on
        //     the current closest car.
        //
        //   Next car: when a different car is now the closest, because
        //     the previous one passed, faded or was overtaken behind the
        //     rider, it fires at its own tier unless already heard at it,
        //     and after a pass even then. The floor below still holds a
        //     lower count without a pass or a floor lapse.
        //
        //   Per-car tier latch: once we have audibly fired at
        //     urgency N for a car, no re-fire for it at the same tier.
        //     Re-fire requires a true tier raise N->N+1, a pass or a
        //     floor lapse after a fade beside the rider (each announces
        //     the car behind though heard), a Clear
        //     (which resets all latches), or the born-close gate
        //     admitting a track it had been silencing (above), which
        //     drops that tid's latch. A full-tier de-escalation does
        //     NOT rearm it.
        // Latch-aware: a new entry whose closest car has already been
        // audibly fired at this tier (its latch survived a deferred or
        // cancelled clear-grace) must not re-fire. Genuinely new cars have
        // latch 0, so urgency >= 1 always passes - this only suppresses a
        // car that flapped out and back within the clear-grace.
        val newEntryRaisesTier =
            newEntries.isNotEmpty() &&
                closestUrgency > prevClosestUrgency &&
                (
                    closestVehicle == null ||
                        closestUrgency > firedTierOf(closestVehicle)
                    )
        val closestChanged = prevKey != null &&
            closestVehicle != null &&
            (closestVehicle.id to closestVehicle.bornAtMs) != prevKey
        val nextCar = closestChanged &&
            (passed || closestUrgency > firedTierOf(closestVehicle))
        // Escalation only counts if it's a true tier raise on the closest
        // car that we haven't already fired for at that tier.
        val escalation = closestVehicle != null &&
            closestUrgency > prevClosestUrgency &&
            closestUrgency > firedTierOf(closestVehicle)
        // Imminent-impact safety override. While the rider is at or
        // below the stationary speed threshold - or, with the low-speed
        // extension on, still moving at <= URGENT_MOVING_MAX_KMH - and
        // ANY vehicle in the close set looks imminent, fire
        // UrgentApproach, repeating at the episode pacing below.
        //
        // One kinematic gate, TTC: time-to-collision at or below
        // TTC_GATE_SECONDS, with a closing-speed floor
        // (TTC_GATE_CLOSING_FLOOR_MS, URGENT_MOVING_CLOSING_FLOOR_MS on
        // the moving path) that filters slow-queue traffic merging into
        // the rider, and a distance ceiling at alertMaxM so we never
        // reach out beyond what the alert envelope is configured for.
        //
        // Bypasses the stationary-suppress dwell. The dwell exists to
        // skip rolling stops mid-turn; it is a 2 s timer used as a
        // proxy for "rider has committed to a stop". When an imminent
        // threat is present the dwell is the wrong gate: TTC is sub-
        // 3 s, and waiting it out leaves the urgent tone silent
        // during the entire reaction window. A rider decelerating into
        // a junction with a closing vehicle is covered by the moving
        // path below, which has NO dwell at all: the threat predicate
        // itself (raised closing floor + TTC) carries the
        // discrimination, and a dwell would eat most of the sub-3 s
        // reaction window the cue exists to protect.
        //
        // No per-tid latch. Industry standards (TCAS, automotive FCW,
        // IEC 60601-1-8 medical, NFPA 72 smoke T3, ISO 7731 industrial)
        // all repeat-while-held for imminent-danger cues. DO NOT add a
        // per-tid latch: threat identity is not what re-arms the cue.
        // The repeat CADENCE within an episode is paced instead (see the
        // episode block below) - repeats continue while the condition
        // holds, at a rate meaningful for a rider rather than per beep
        // cooldown, and a genuinely-faster new closer overrides the
        // pacing immediately. Known interaction: because UrgentApproach
        // never writes firedTier, a car that de-escalates a full
        // tier after an urgent volley and then re-approaches can re-Beep
        // where the stationary-only behaviour stayed latched. Corpus
        // replay measured 11 such beeps across 105 rides - accepted,
        // since the re-approach is genuinely new threat information
        // after an imminent episode.
        // `stableClose` preserves the upstream order from
        // `RadarV2Decoder.snapshot()`, which sorts by `distanceM`
        // ascending. So `firstOrNull` here returns the CLOSEST
        // imminent-impact threat: the one the cue is about, and the one
        // whose id and distance the capture log attributes it to.
        val urgentViaMoving = urgentLowSpeedEnabled &&
            !riderBelowStationaryForUrgent &&
            bikeSpeedMs != null &&
            bikeSpeedMs * 3.6f <= URGENT_MOVING_MAX_KMH
        // Moving fires demand a stricter closing floor than the
        // stationary 6 m/s; a stationary rider keeps the 6 m/s floor.
        val urgentClosingFloor =
            if (urgentViaMoving) URGENT_MOVING_CLOSING_FLOOR_MS else TTC_GATE_CLOSING_FLOOR_MS
        // Feed the predicted-pass fit with this frame's sightings BEFORE
        // evaluating the trigger, so the veto judges each candidate on the
        // freshest data (including the frame that would fire).
        updateLateralHistory(vehicles, nowMs)
        val imminentImpactTrigger = if (!riderBelowStationaryForUrgent && !urgentViaMoving) {
            null
        } else {
            stableClose.firstOrNull { v ->
                // Closing speed in m/s, positive = approaching.
                val closingMs = -v.speedMs
                val byTtc = closingMs >= urgentClosingFloor &&
                    closingMs >= TTC_GATE_CLOSING_FLOOR_MS &&
                    v.distanceM in 0..alertMaxM &&
                    v.distanceM.toFloat() / closingMs <= TTC_GATE_SECONDS
                byTtc && urgentLaterallyPlausible(v, passClearanceM, nowMs, urgentUnconfidentWaitEnabled)
            }
        }
        // Urgent episode pacing. A qualifying-target gap longer than
        // URGENT_EPISODE_GAP_MS lapses the episode; the next fire is a
        // fresh first warning. Within an episode, fires are paced at
        // URGENT_EPISODE_REPEAT_MS - except a candidate closing at least
        // URGENT_NEW_THREAT_CLOSING_DELTA_MS faster than the episode's
        // peak, which is new severity and fires immediately. The peak
        // ratchets on EVERY qualifying check, audible or paced-out, so a
        // silent creep of ever-slightly-faster cars cannot re-trigger -
        // only a step change can. Peak/seen updates happen AFTER the
        // allow decision so a candidate is always judged against the
        // episode state before it arrived.
        if (imminentImpactTrigger != null &&
            urgentLastQualifyingSeenMs != NOT_INITIALIZED &&
            nowMs - urgentLastQualifyingSeenMs > URGENT_EPISODE_GAP_MS
        ) {
            urgentEpisodePeakClosing = 0f
            urgentFiredThisEpisode = false
        }
        val triggerClosingMs = imminentImpactTrigger?.let { -it.speedMs } ?: 0f
        // A car that has waited, with no urgent heard since its wait began, is
        // judged against its own bar: the episode peak when the wait began,
        // raised only by its own checks below. No other car's check raises it,
        // which can add at most one cue inside the pacing window; above all,
        // cars it shadowed while held must not (`a car released from its wait
        // keeps the new-severity bypass it arrived with`, `a car paced behind
        // a waiting one does not raise its bar for later either`), while its
        // own creep still ratchets (`a released car's own speed raises its
        // bar, as the episode peak would`). Only with the wait on.
        val waited = imminentImpactTrigger
            ?.takeIf { urgentUnconfidentWaitEnabled }
            ?.let { t -> unconfidentWaits[t.id]?.takeIf { it.bornAtMs == t.bornAtMs } }
            ?.takeIf { urgentLastFireMs == NOT_INITIALIZED || urgentLastFireMs < it.sinceMs }
        // An episode lapse zeroes the peak while a wait keeps its older bar;
        // the min holds the bar to the peak, so it can only bring a cue
        // earlier.
        val bypassPeak = waited?.let { minOf(it.peakClosing, urgentEpisodePeakClosing) } ?: urgentEpisodePeakClosing
        val urgentAllowedByEpisode = imminentImpactTrigger != null &&
            (
                !urgentFiredThisEpisode ||
                    (urgentLastFireMs != NOT_INITIALIZED && nowMs - urgentLastFireMs >= URGENT_EPISODE_REPEAT_MS) ||
                    triggerClosingMs >= bypassPeak + URGENT_NEW_THREAT_CLOSING_DELTA_MS
                )
        if (imminentImpactTrigger != null) {
            urgentLastQualifyingSeenMs = nowMs
            if (triggerClosingMs > urgentEpisodePeakClosing) {
                urgentEpisodePeakClosing = triggerClosingMs
            }
            waited?.let { if (triggerClosingMs > it.peakClosing) it.peakClosing = triggerClosingMs }
        }
        val anyImminentImpact = urgentAllowedByEpisode
        val triggered = newEntryRaisesTier || nextCar || escalation || anyImminentImpact
        if (triggered) beepPending = true
        when {
            nextCar -> pendingRule = "handover"
            newEntryRaisesTier && closestVehicle?.id in newEntries -> pendingRule = "new_entry"
            // A tier-raising new entry that is not the closest raises the
            // closest's tier, which is an escalation.
            escalation -> pendingRule = "escalation"
            anyImminentImpact -> pendingRule = "urgent"
        }

        // Scale the regular-Beep cooldown by rider speed. Do NOT
        // scale the UrgentApproach cadence; a slow / stationary rider in
        // front of an imminent threat gets the repeated warning at the
        // episode pacing, never widened by the slow-speed band.
        val sinceLastBeep = nowMs - lastBeepAtMs
        // E1: a strict tier raise (escalation) on the closest tid is new
        // threat information, not same-tier chatter, so per [escalationBypass]
        // it can bypass the inter-beep cooldown and fire the same frame
        // instead of being deferred (and dropped if the car overtakes before
        // the cooldown expires). The per-tid latch still blocks same-tier
        // re-fires, so this only adds the escalation beep the cooldown would
        // have dropped - it never silences anything.
        val escalationBypassesCooldown = when (escalationBypass) {
            EscalationCooldownBypass.NONE -> false
            EscalationCooldownBypass.ALL -> escalation
            EscalationCooldownBypass.TOP_TIER -> escalation && closestUrgency >= 3
        }
        val cooldownDone = when {
            // The urgent cue is the action channel; an awareness beep must not
            // be able to mute it. Its own episode pacing
            // ([URGENT_EPISODE_REPEAT_MS] plus the new-severity override) is
            // what limits repeats.
            anyImminentImpact ->
                urgentCooldown == UrgentCooldown.EPISODE_ONLY ||
                    sinceLastBeep >= minBeepGapMs
            escalationBypassesCooldown -> true
            else -> sinceLastBeep >= effectiveMinBeepGapMs(bikeSpeedMs)
        }

        // Clear-grace state machine. The all-clear is gated on RAW physical
        // presence (behindPresent), not the beep-path close set: while any car
        // is physically behind in range - even one docked as
        // isAlongsideStationary, or returning under a new tid - the Clear is
        // force-cancelled, so a still-present car can never fire "road clear".
        // The Clear (and the per-track latch wipe) is deferred until behind has
        // stayed empty for clearGraceMs. closeEpisodeActive is the arming latch:
        // once a stable-close track existed this episode, the Clear still arms
        // when the car finally leaves, even though the docked window kept
        // stableClose (and prevStableClose) empty for many frames. The
        // surviving firedTier latch suppresses any same-car re-beep
        // through the latch-aware new-entry / escalation gates.
        // Turn-aware clear deferral: an empty behind-set mid-corner is a
        // radar blackout, not an empty road - cornering sweeps the rear cone
        // off every followed car. While the rider is TURNING with a live
        // episode, keep cancelling the pending Clear, for as long as TURNING
        // lasts. On the first HOLD frame, with the road still reading
        // empty, anchor an adaptive tail: the follower needs
        // lastBehindDistanceM / riderSpeed more seconds to traverse the same
        // corner (it runs the rider's path offset by its following
        // distance). A car that fails to reappear within the tail has
        // genuinely turned off, and the deferred Clear fires after the
        // normal grace. Any behind-present frame cancels the tail - the
        // follower is back, normal clear semantics resume. Delayed all-clear
        // over false all-clear, same asymmetry as the grace itself.
        if (stableTids.isNotEmpty()) closeEpisodeActive = true
        if (behindPresent) {
            lastBehindDistanceM = behindPresentVehicles.minOf { it.distanceM }
            turnDeferUntilMs = Long.MIN_VALUE
        }
        val turningBlackout = turnState == TurnStateDecider.State.TURNING && closeEpisodeActive
        if (turningBlackout) {
            turnDeferUntilMs = Long.MIN_VALUE
        } else if (turnState == TurnStateDecider.State.HOLD &&
            closeEpisodeActive &&
            !behindPresent &&
            turnDeferUntilMs == Long.MIN_VALUE
        ) {
            // Anchor once per turn. The speed floor keeps the tail finite
            // for a stopped or crawling rider; the clamps bound it for
            // degenerate distance/speed readings.
            val tailMs =
                (lastBehindDistanceM / max(bikeSpeedMs ?: 0f, TURN_TAIL_MIN_SPEED_MS) * 1000)
                    .toLong()
                    .coerceIn(TURN_TAIL_MIN_MS, TURN_TAIL_MAX_MS)
            turnDeferUntilMs = nowMs + tailMs
            onTurnDefer(tailMs)
        }
        // The tail outlives the HOLD state on purpose: a short HOLD must not
        // cut the deferral off before the follower's catch-up time elapses.
        if (behindPresent || turningBlackout || nowMs < turnDeferUntilMs) {
            clearPending = false
        } else if (closeEpisodeActive && !clearPending) {
            clearPending = true
            clearPendingSinceMs = nowMs
        }
        if (clearPending && clearPendingSinceMs != nowMs && gapEnded) {
            onGateEvent("# gate clear-restart gap_ms=${nowMs - lastDecideAtMs}")
            clearPendingSinceMs = nowMs
        }
        lastDecideAtMs = nowMs
        val clearGraceElapsed = clearPending &&
            !behindPresent &&
            (nowMs - clearPendingSinceMs) >= clearGraceMs

        val event: Event = when {
            clearGraceElapsed -> {
                lastBeepAtMs = nowMs
                beepPending = false
                firedTier.clear()
                stepFloor = 0
                urgentFloorCar = null
                bornCloseGate.onClear()
                turnDeferUntilMs = Long.MIN_VALUE
                clearPending = false
                closeEpisodeActive = false
                Event.Clear
            }
            beepPending && cooldownDone && stableTids.isNotEmpty() -> {
                when {
                    anyImminentImpact -> {
                        // Held imminent threat: re-fire at the episode
                        // pacing until it clears.
                        lastBeepAtMs = nowMs
                        beepPending = false
                        urgentLastFireMs = nowMs
                        urgentFiredThisEpisode = true
                        stepFloor = 3
                        urgentFloorCar = imminentImpactTrigger.id to imminentImpactTrigger.bornAtMs
                        passedCars.remove(urgentFloorCar)
                        floorSeenAtMs = nowMs
                        Event.UrgentApproach(
                            viaMovingPath = urgentViaMoving,
                            triggerTid = imminentImpactTrigger.id,
                            triggerDistanceM = imminentImpactTrigger.distanceM,
                            triggerClosingMs = -imminentImpactTrigger.speedMs,
                            triggerRangeXm = imminentImpactTrigger.rangeXm,
                        )
                    }
                    riderStationary -> {
                        // Stationary, no imminent threat — suppress
                        // ordinary beeps. Don't consume cooldown or
                        // beepPending: when the rider rolls off, the
                        // next decide() call can fire same-frame.
                        val v = closestVehicle
                        if (v != null && stationaryHoldsLogged.add(Triple(v.id, v.bornAtMs, closestUrgency))) {
                            onGateEvent(
                                "# gate stationary tid=${v.id} tier=$closestUrgency d=${v.distanceM}" +
                                    " eff=${alertDistanceM(v)} floor=$stepFloor",
                            )
                        }
                        Event.None
                    }
                    else -> {
                        val v = closestVehicle
                        // Born-close veto. Consume the pending beep
                        // WITHOUT touching lastBeepAtMs or the per-tid
                        // latch: no audio happened, so the cooldown must
                        // not advance and a later admission re-fire must
                        // see a clean latch.
                        if (v != null && bornCloseGate.isGated(v)) {
                            beepPending = false
                            bornCloseGate.noteSuppressed(v)
                            onGateEvent(
                                "# gate suppress tid=${v.id} tier=$closestUrgency" +
                                    " d=${v.distanceM} eff=${alertDistanceM(v)}" +
                                    " closing=${-v.speedMs}" +
                                    " birth_d=${v.bornDistanceM} turn=$turnState",
                            )
                            Event.None
                        } else if (closestUrgency < stepFloor) {
                            // Held back like the veto above, with no audio
                            // and no latch: the car is heard once it reaches
                            // the floor, through the escalation rule.
                            beepPending = false
                            onGateEvent(
                                "# gate step-down tid=${v?.id} tier=$closestUrgency floor=$stepFloor" +
                                    " d=${v?.distanceM}",
                            )
                            Event.None
                        } else {
                            lastBeepAtMs = nowMs
                            beepPending = false
                            stepFloor = maxOf(stepFloor, closestUrgency)
                            // The guard is defensive: beepPending should
                            // not reach here with no closest track, and
                            // the tier latch has nothing to key on if it
                            // does. The cue fires either way.
                            if (v != null) {
                                passedCars.remove(v.id to v.bornAtMs)
                                firedTier[v.id] = v.bornAtMs to closestUrgency
                                floorSeenAtMs = nowMs
                                lapseAfterNearFade = false
                            }
                            lastBeepRule = pendingRule
                            Event.Beep(count = closestUrgency)
                        }
                    }
                }
            }
            else -> Event.None
        }

        prevStableClose = stableTids
        prevClosestUrgency = if (stableTids.isEmpty()) 0 else closestUrgency
        prevClosestKey = closestVehicle?.let { it.id to it.bornAtMs }
        prevClosestDistanceM = closestVehicle?.distanceM ?: Int.MAX_VALUE
        prevClosestGhost = closestVehicle?.let { bornCloseGate.isGated(it) } ?: false
        prevCloseRaw = inRange.mapTo(HashSet()) { it.id }
        prevBehindRaw = behindPresentTids
        return event
    }

    fun reset() {
        bornCloseGate.reset()
        consecutiveClose.clear()
        framesSinceLastSeen.clear()
        firedTier.clear()
        prevClosestKey = null
        prevClosestDistanceM = Int.MAX_VALUE
        prevClosestGhost = false
        stepFloor = 0
        passedCars.clear()
        urgentFloorCar = null
        floorSeenAtMs = 0L
        lapseAfterNearFade = false
        lastBehindDistanceM = 0
        turnDeferUntilMs = Long.MIN_VALUE
        prevStableClose = emptySet()
        prevClosestUrgency = 0
        lastBeepAtMs = Long.MIN_VALUE / 2
        beepPending = false
        pendingRule = ""
        clearPending = false
        clearPendingSinceMs = 0L
        lastDecideAtMs = 0L
        closeEpisodeActive = false
        prevCloseRaw = emptySet()
        prevBehindRaw = emptySet()
        lastNotStationaryAtMs = NOT_INITIALIZED
        lateralHistory.clear()
        lastSightingMs.clear()
        historyBornAtMs.clear()
        passGateLogged.clear()
        passGateOkLogged.clear()
        ceilingLogged.clear()
        rxVetoLogged.clear()
        urgentLastQualifyingSeenMs = NOT_INITIALIZED
        urgentLastFireMs = NOT_INITIALIZED
        urgentEpisodePeakClosing = 0f
        urgentFiredThisEpisode = false
        unconfidentWaits.clear()
    }

    /** Append this frame's usable lateral sightings to the per-track fit
     *  history and drop the runs whose tracks have gone. `isBehind` tracks are
     *  useless for the pass prediction (already past the rider);
     *  `lateralUnknown` frames carry a held-over lateral value, not a
     *  measurement, and would bias the fit toward a stale offset - but they
     *  DO keep the track alive, see [lastSightingMs].
     *
     *  A sighting identical to the deque tail refreshes the tail's
     *  timestamp instead of appending. The decoder snapshot repeats a
     *  track's HELD values on every notify that didn't re-measure it, so
     *  in traffic each real measurement arrives followed by duplicates;
     *  appending them evicted the older, spread-out samples from the
     *  window and collapsed the fit's distance span below its confidence
     *  floor - the predicted-pass veto then failed open on exactly the
     *  adjacent-lane passes it exists to reject (ride evidence: a rider
     *  stopped at a light, every urgent cue of the ride an adjacent-lane
     *  pass, none of them with a usable fit). A
     *  duplicated measurement carries no new fit information, so
     *  collapsing genuine repeats too costs nothing; refreshing the
     *  timestamp keeps the gap-reset semantics for hovering tracks. */
    private fun updateLateralHistory(vehicles: List<Vehicle>, nowMs: Long) {
        for (v in vehicles) {
            if (v.isBehind) continue
            // Read before stamping: the gap that identifies a recycled tid is
            // the one BEFORE this frame.
            val previouslySeenMs = lastSightingMs[v.id]
            lastSightingMs[v.id] = nowMs
            if (v.lateralUnknown) continue
            val h = lateralHistory.getOrPut(v.id) { ArrayDeque() }
            val recycled = historyBornAtMs.put(v.id, v.bornAtMs)?.let { it != v.bornAtMs } ?: false
            if (recycled || (previouslySeenMs != null && nowMs - previouslySeenMs > URGENT_PASS_HISTORY_RESET_MS)) {
                // Same tid after a dead gap = a recycled track id. A fit
                // seeded with the previous car's geometry would be lying.
                h.clear()
                // Drop the logged-verdict memo HERE, not in the stale sweep
                // below: this frame re-stamps the track to nowMs, so by the
                // time the sweep runs it no longer looks stale and the new
                // car would inherit the old one's verdict - and its own first
                // decision would be deduped into silence.
                passGateLogged.remove(v.id)
                passGateOkLogged.remove(v.id)
            }
            val tail = h.lastOrNull()
            if (tail != null && tail.distanceM == v.distanceM && tail.rangeXm == v.rangeXm) {
                h.removeLast()
            }
            h.addLast(LateralSample(nowMs, v.distanceM, v.rangeXm))
            while (h.size > URGENT_PASS_HISTORY_MAX) h.removeFirst()
        }
        // Drop whole tracks the radar has stopped reporting, so a recycled tid
        // can never be judged on another car's history.
        // A fit the radar has stopped refreshing stops being evidence, however
        // present the track still is. Why the bound is where it is, and what it
        // widened: [URGENT_PASS_UNMEASURED_MAX_MS].
        // The empty-deque arm is unreachable rather than dead: an entry is only
        // ever created immediately before a sample is appended, and the sole
        // in-place removal clears then appends. It is kept because an empty fit
        // IS stale by definition, so if that ever stops holding this drops the
        // entry rather than carrying a fit with nothing in it.
        val staleFits = lateralHistory.entries
            .filter { (_, deque) ->
                val newest = deque.lastOrNull()
                newest == null || nowMs - newest.atMs > URGENT_PASS_UNMEASURED_MAX_MS
            }
            .map { it.key }
        for (tid in staleFits) {
            val newest = lateralHistory.remove(tid)?.lastOrNull()
            // The memos shadow the history. A fit rebuilt after this is a new
            // fit, so its first verdict has to reach the log rather than being
            // deduped against the one the discarded history earned.
            passGateLogged.remove(tid)
            passGateOkLogged.remove(tid)
            // Only worth a line while the radar is still reporting the track:
            // that is the case where a live candidate silently stops being
            // judged, and it is what a capture has to show to be readable.
            if (newest != null && lastSightingMs[tid] == nowMs) {
                onGateEvent(
                    "# gate urgent-pass-stale tid=$tid" +
                        " unmeasured_ms=${nowMs - newest.atMs}",
                )
            }
        }
        lastSightingMs.entries.removeAll { (tid, seenMs) ->
            val gone = nowMs - seenMs > URGENT_PASS_HISTORY_RESET_MS
            if (gone) {
                lateralHistory.remove(tid)
                historyBornAtMs.remove(tid)
                // The logged-verdict memos shadow the history: a recycled tid
                // must not inherit the previous car's line and so go unlogged.
                passGateLogged.remove(tid)
                passGateOkLogged.remove(tid)
            }
            gone
        }
    }

    /** Lateral-plausibility vetoes for an urgent candidate; true = the
     *  candidate may fire. Fails OPEN where no lateral truth exists: no
     *  lateral data (`rangeXm == 0f` from lateral-free sources decodes as
     *  dead centre and passes) and unconfident fits fire, though with
     *  [waitEnabled] an unconfident fit is first held by
     *  [heldForUnconfidentWait] and may be vetoed once it matures; an
     *  unknown-sentinel firing frame stands down only the instantaneous
     *  off-axis veto, never the history-derived pass prediction. */
    private fun urgentLaterallyPlausible(v: Vehicle, passClearanceM: Float, nowMs: Long, waitEnabled: Boolean): Boolean {
        // Unknown-sentinel frames hold a carried-forward lateral value, not
        // a measurement, so the OFF-AXIS veto (an instantaneous read of the
        // firing frame) stands down. The PREDICTED-PASS veto does NOT: its
        // fit is built exclusively from the track's prior MEASURED frames
        // ([updateLateralHistory] skips unknown frames), so it needs nothing
        // from the firing frame. Standing it down too was a field false
        // positive: the radar drops lateral measurement exactly when a car
        // rides the cone edge - far off-axis - so "lateral unknown" arrives
        // correlated with the very geometry the veto exists to reject, and a
        // wide parallel-lane pass (12 measured samples predicting ~5.5 m)
        // fired the urgent cue on the one frame whose lateral went unknown.
        if (!v.lateralUnknown) {
            // Off-axis veto: two-plus lanes to the side on the firing frame
            // is crossing/parallel traffic, not an impact line.
            if (abs(v.rangeXm) > URGENT_LATERAL_MAX_M) {
                logPassGate(v.id, "offaxis") {
                    "# gate urgent-offaxis tid=${v.id} d=${v.distanceM} rx=${v.rangeXm}"
                }
                return false
            }
        }
        // Predicted-pass veto: only with a confident fit.
        return when (val fit = predictedPassFit(v.id)) {
            is PassFit.Unconfident -> !(waitEnabled && heldForUnconfidentWait(v, nowMs))
            is PassFit.FreshOverride -> {
                // The fail-open path: the freshest measurement is near
                // centre, so no wider fit is asked. `fallback=fit` marks the
                // case worth reading later, where a fit over the whole
                // approach existed and was not allowed to judge;
                // `fallback=none` is a track with too little history for
                // any fit (`AlertDeciderPassOpenLogTest`).
                logPassGate(v.id, if (fit.staleFit) "open" else "open-nofit") {
                    "# gate urgent-pass-open tid=${v.id} newest_rx=${fit.newestRangeXm} d=${v.distanceM}" +
                        " fallback=${if (fit.staleFit) "fit" else "none"}"
                }
                true
            }
            is PassFit.Confident -> {
                val (minClearance, threshold) = when (passScoring) {
                    PassScoring.BIKE_ENVELOPE -> fit.minClearanceM to passClearanceM
                    PassScoring.RADAR_POINT -> abs(fit.predictedRangeXm) to URGENT_PASS_LATERAL_MIN_M
                }
                // A predicted hit scores zero and is never vetoed, however
                // low the rider sets the margin. Without the second term a
                // margin of zero would veto exactly the case the cue exists
                // for ("a predicted hit is never vetoed, even at a zero
                // margin" pins it).
                val veto = minClearance >= threshold && minClearance > 0f
                // Both verdicts are logged, not just the veto: otherwise a
                // fired cue records the threshold with no value beside it,
                // and a confident pass reads the same as no fit at all.
                // min_clearance is a distance and carries no side, so the
                // signed intercept rides along - a mount offset shows up as
                // decisions stacking on one side, which needs a sign to see.
                val tag = if (veto) "veto" else "ok"
                val message = {
                    "# gate urgent-pass-$tag tid=${v.id} fit=${fit.source}" +
                        " min_clearance=$minClearance gate_clearance_m=$threshold" +
                        " intercept=${fit.predictedRangeXm} d=${v.distanceM}"
                }
                if (veto) {
                    logPassGate(v.id, "veto:${fit.source}", message)
                } else if (passGateOkLogged.getOrPut(v.id) { HashSet() }.add(fit.source)) {
                    onGateEvent(message())
                }
                !veto
            }
        }
    }

    /** True while [v], judged with no confident fit, is still inside its
     *  wait. The wait starts on the first frame its birth is judged so and
     *  runs [URGENT_UNCONFIDENT_WAIT_MS], once per birth: it is not
     *  restarted when the track stops qualifying and comes back
     *  (`a track is waited once in its life`). Nothing ends it early here;
     *  a fit that matures meanwhile is judged by the normal veto, which
     *  silences a wide pass and lets anything inside the margin fire, pacing
     *  permitting, and a newest sample inside [URGENT_PASS_LATERAL_MIN_M]
     *  fails open on its own.
     *
     *  A track with no measured lateral sample is never held: no fit can
     *  mature on it, so the wait would be pure delay
     *  (`a candidate never measured laterally is not held`). A
     *  lateral-unknown frame on a measured track IS held, deliberately: the
     *  radar drops lateral as a car rides the edge of its cone, so that frame
     *  comes with the off-axis geometry the wait is for (`a lateral-unknown
     *  firing frame with a measured unconfident history is held`).
     *
     *  Its start and its run-out are logged once each, through their own
     *  flag rather than [passGateLogged], which would re-arm the verdicts
     *  deduped there. */
    private fun heldForUnconfidentWait(v: Vehicle, nowMs: Long): Boolean {
        if (lateralHistory[v.id].isNullOrEmpty()) return false
        val prev = unconfidentWaits[v.id]
        val wait = if (prev != null && prev.bornAtMs == v.bornAtMs) {
            prev
        } else {
            onGateEvent("# gate urgent-pass-wait-start tid=${v.id} d=${v.distanceM} newest_rx=${lateralHistory[v.id]?.lastOrNull()?.rangeXm}")
            UnconfidentWait(v.bornAtMs, nowMs, urgentEpisodePeakClosing).also { unconfidentWaits[v.id] = it }
        }
        if (nowMs - wait.sinceMs < URGENT_UNCONFIDENT_WAIT_MS) return true
        if (!wait.overLogged) {
            wait.overLogged = true
            onGateEvent("# gate urgent-pass-wait-over tid=${v.id} d=${v.distanceM}")
        }
        return false
    }

    /** Emit a pass-gate decision to the capture log when it differs from the
     *  last one recorded for the track. This gate is evaluated inside the
     *  urgent-candidate search on every frame, so a car lingering as a
     *  candidate beside the rider is judged many times a second; only a
     *  CHANGE in what the gate DECIDED is news.
     *
     *  [verdict] is the dedupe key and must carry no per-frame numbers.
     *  Keying on the formatted line instead would defeat the whole purpose:
     *  distance ticks down and the fitted intercept jitters every frame, so
     *  a dwelling car would emit a fresh "identical" verdict at frame rate.
     *  The numbers still reach the log - they ride in [message], recorded on
     *  the transition that is worth reading later.
     *
     *  This memo holds the off-axis verdict, the veto per fit window, and the
     *  open verdict under two keys, with and without a fit passed over. The
     *  two open keys can alternate on one track as its history gains and
     *  loses span, so a track's lines are bounded by changes of key, not by
     *  one per verdict. The second open key re-arms nothing: an off-axis or
     *  veto line is emitted whenever the slot holds anything else, both open
     *  keys are something else, and so those lines land on the frames they
     *  would with one key. The confident-PASS verdict keeps its own memo
     *  ([passGateOkLogged]) and must not be written here: it comes between
     *  two vetoes at the margin, and would re-arm the second.
     *
     *  A consequence worth knowing before reading a capture: a confident
     *  pass does not change the slot, so these lines are not a chronology. On
     *  veto -> pass -> veto the second veto is deduped, so the last gate line
     *  for that track says `ok` while the verdict in force was `veto`. Read
     *  the set of lines, not the last one. */
    private fun logPassGate(tid: Int, verdict: String, message: () -> String) {
        if (passGateLogged[tid] == verdict) return
        passGateLogged[tid] = verdict
        onGateEvent(message())
    }

    /** Outcome of the pass prediction for one track: either a trusted
     *  intercept (with the window that produced it, for the capture log),
     *  no usable fit with a newest sample off to the side or no sample at
     *  all, or a newest sample near centre with no confident recent fit,
     *  which is never judged on the whole-history fit. The last two both
     *  fail OPEN; they are distinct because only the first of them can be
     *  held by the Experimental wait. */
    private sealed interface PassFit {
        /** [predictedRangeXm] is the fitted offset where the track draws
         *  level with the RADAR; [minClearanceM] is the closest the same
         *  fitted line comes to the bike's centreline anywhere along the
         *  bike. Both are carried so [PassScoring] can pick without
         *  refitting. */
        data class Confident(
            val predictedRangeXm: Float,
            val minClearanceM: Float,
            val source: String,
        ) : PassFit
        data object Unconfident : PassFit

        /** [staleFit] says whether the whole history had a fit to offer. It
         *  is for the capture log only and decides nothing. */
        data class FreshOverride(val newestRangeXm: Float, val staleFit: Boolean) : PassFit
    }

    /** Least-squares extrapolation of the track's lateral offset at
     *  distance 0 (the pass point). Fits the newest
     *  [URGENT_PASS_RECENT_FIT_WINDOW] samples first - the short window
     *  reacts to a genuine swerve toward the rider within a couple of
     *  frames. When that window is unconfident (thin, or covering too
     *  narrow a distance band), falls back to the full retained history:
     *  near the pass point the recent samples bunch at nearly one
     *  distance (a stopped rider watching a car walk the last metres in,
     *  or a track that hovered before committing), and judging only that
     *  band left the veto blind exactly where the stationary urgent
     *  fires (ride evidence: the false urgents all fired inside
     *  10 m with a span-starved recent window, while the full approach
     *  showed a committed 2.5-3.5 m side pass).
     *
     *  The fallback may only veto where the newest MEASURED sample
     *  corroborates it. That window necessarily holds stale approach
     *  geometry, and a least-squares fit lets dozens of old wide-offset
     *  points outvote the handful showing a car swinging INTO the rider's
     *  line. A car whose latest measured offset is already inside
     *  [URGENT_PASS_LATERAL_MIN_M] is not committed to a side pass -
     *  whatever lane it held on the approach - so the stale fit does not
     *  get to veto it.
     *
     *  Everything here fails OPEN: an unconfident fit, a refused
     *  corroboration, and a track never measured across enough approach
     *  all let the cue fire. A first warning is delayed for lack of a
     *  confident fit only with the Experimental wait switched on, and only
     *  on an unconfident fit ([URGENT_UNCONFIDENT_WAIT_MS]). */
    private fun predictedPassFit(tid: Int): PassFit {
        val all = lateralHistory[tid]?.toList().orEmpty()
        val recent = all.takeLast(URGENT_PASS_RECENT_FIT_WINDOW)
        fitLine(recent)?.let { return confident(it, "recent") }
        val newest = all.lastOrNull() ?: return PassFit.Unconfident
        // Deliberately NOT the configured clearance. The veto asks "is this
        // predicted to clear me?", which is the rider's margin; this asks "is
        // the freshest measurement close enough that a STALE fit must not be
        // trusted?", which is a question about the fit and not about comfort.
        // Tying them together narrows this fail-open every time a rider
        // tightens the margin, and it is the guard that fires the cue for a
        // car crossing INTO the rider's line (AlertDeciderTest, "stale
        // side-pass history cannot veto a car swinging into the rider").
        // Returned before the whole-history fit is judged, with or without one
        // to judge: this order is also what keeps a near-centre candidate out
        // of the Experimental wait, which checks no lateral itself.
        if (abs(newest.rangeXm) < URGENT_PASS_LATERAL_MIN_M) {
            return PassFit.FreshOverride(newest.rangeXm, staleFit = fitLine(all) != null)
        }
        val fallback = fitLine(all) ?: return PassFit.Unconfident
        return confident(fallback, "fallback")
    }

    /** Package a fitted line as a [PassFit.Confident], carrying both the
     *  radar-point offset and the whole-bike minimum so [PassScoring] can
     *  choose without refitting. The line is straight, so its closest
     *  approach to the centreline over a span is at one of the two ends
     *  unless it crosses the centreline in between - which is a predicted
     *  hit, clearance zero. */
    private fun confident(line: Pair<Float, Float>, source: String): PassFit.Confident {
        val (a, b) = line
        val front = a + b * -BIKE_AHEAD_OF_RADAR_M
        val rear = a + b * BIKE_BEHIND_RADAR_M
        val clearance = if ((front > 0f) != (rear > 0f)) 0f else minOf(abs(front), abs(rear))
        return PassFit.Confident(a, clearance, source)
    }

    /** Least-squares fit of rangeXm = a + b * distanceM over [samples],
     *  returning intercept and slope. Null when the samples are too thin to
     *  trust - fewer than [URGENT_PASS_FIT_MIN_POINTS] points or an approach
     *  span shorter than [URGENT_PASS_FIT_MIN_SPAN_M] (a line extrapolated
     *  from a narrow distance band amplifies radar jitter). */
    private fun fitLine(samples: List<LateralSample>): Pair<Float, Float>? {
        if (samples.size < URGENT_PASS_FIT_MIN_POINTS) return null
        val minD = samples.minOf { it.distanceM }
        val maxD = samples.maxOf { it.distanceM }
        if (maxD - minD < URGENT_PASS_FIT_MIN_SPAN_M) return null
        val n = samples.size.toDouble()
        val sumD = samples.sumOf { it.distanceM.toDouble() }
        val sumX = samples.sumOf { it.rangeXm.toDouble() }
        val sumDd = samples.sumOf { it.distanceM.toDouble() * it.distanceM }
        val sumDx = samples.sumOf { it.distanceM.toDouble() * it.rangeXm }
        val denom = n * sumDd - sumD * sumD
        if (denom <= 0.0) return null
        val b = (n * sumDx - sumD * sumX) / denom
        return ((sumX - b * sumD) / n).toFloat() to b.toFloat()
    }

    /**
     * Scale the inter-beep cooldown by current rider speed. Slow
     * traffic / lights gets a wider cooldown; fast descents get a
     * tighter one. Returns the base [minBeepGapMs] when no speed signal
     * is available (the no-eBike, no-radar-speed fallback path).
     *
     * Since E1 ([escalationBypass] = [EscalationCooldownBypass.ALL] by
     * default), a strict tier raise bypasses the cooldown entirely, so
     * this scaling no longer gates tier raises - it governs only the
     * residual non-escalation pending-beep paths (e.g. a beep deferred
     * across a stationary-suppress window, then released on roll-off).
     * The band split is exercised directly by `effectiveMinBeepGapMs`
     * unit tests and end-to-end under [EscalationCooldownBypass.NONE].
     *
     * When eBike is bonded the caller supplies [bikeSpeedMs] from the
     * bike's wheel-speed sensor (sub-second ground truth). When eBike is
     * absent, or its data has gone stale, the caller supplies the radar's
     * bike-speed field (from the V2 device-status frame); the decider
     * doesn't care about the
     * source, only the magnitude.
     */
    internal fun effectiveMinBeepGapMs(bikeSpeedMs: Float?): Long {
        if (bikeSpeedMs == null) return minBeepGapMs
        val kmh = bikeSpeedMs * 3.6f
        return when {
            kmh < SPEED_AWARE_COOLDOWN_SLOW_KMH -> minBeepGapMs * 2
            kmh > SPEED_AWARE_COOLDOWN_FAST_KMH -> minBeepGapMs / 2
            else -> minBeepGapMs
        }
    }

    /**
     * Distance the awareness tiers are scored on: the target's TRUE range,
     * not its along-axis [Vehicle.distanceM].
     *
     * `distanceM` is the radar's rangeY - how far back a target is along the
     * bike's axis, with its lateral offset thrown away. That collapses as a
     * vehicle draws abeam, so a car leaving the road to the side climbs the
     * tiers exactly like one closing in. Observed on the road: a car turning
     * off at a junction held ~8.7 m of lateral offset while its rangeY fell
     * 13.9 -> 7.4 m, earning the top-tier cue, though its true range never
     * came inside 10.8 m. Tiering on the hypotenuse makes departure sound
     * like departure.
     *
     * One-sided by construction: `hypot >= rangeY` on every frame, so a tier
     * scored on true range crosses its boundary on the same frame as the
     * rangeY scoring or a later one, never an earlier one. For a
     * genuinely-behind car the two agree closely (a dead-behind car with 2 m
     * of lateral offset crosses the tier-3 boundary at 9.80 m of rangeY
     * instead of 10.0). For an off-axis car the escalation arrives later or
     * not at all: a departing car whose true range never comes inside a
     * boundary keeps its lower tier, which is the intended behaviour, not a
     * cost - `a car drawing abeam does not reach the top tier` pins it, and
     * the missing top-tier cue there is not a regression to be fixed.
     *
     * Scope is the tier score and which vehicle the audio describes, nothing
     * else. Close-set entry, the all-clear presence gate and the
     * urgent-impact gate do not call this helper and keep reading
     * `distanceM`, deliberately: rangeY is the smaller of the two, so each of
     * those keeps the broader trigger - a track is admitted, a "road clear"
     * is withheld, and the act-now cue is armed on the along-axis distance.
     *
     * Uses the mount-offset-corrected [Vehicle.rangeXm], since the question
     * is the range to the RIDER. Fails open on [Vehicle.lateralUnknown]: with
     * no lateral measurement this returns `distanceM` unchanged, i.e. exactly
     * today's behaviour, so an unmeasured frame can never hold a cue back.
     * The decoder carries a stale lateral value across the whole sentinel run
     * and honouring it would delay a real car's escalation on data the
     * decoder itself flags as not a measurement.
     */
    private fun alertDistanceM(v: Vehicle): Float = if (tierDistance == TierDistance.ALONG_AXIS || v.lateralUnknown) {
        v.distanceM.toFloat()
    } else {
        hypot(v.distanceM.toFloat(), v.rangeXm)
    }

    private fun urgencyFor(distM: Float, alertMaxM: Int): Int {
        val third = alertMaxM / 3f
        return when {
            distM <= third -> 3
            distM <= 2f * third -> 2
            else -> 1
        }
    }

    companion object {
        /** Rider speed (m/s) at or below which the rider counts as stationary,
         *  and above which, strictly, as moving for a pass
         *  (`the closest fading beside a stopped rider is not a pass`).
         *  [RideStatsAccumulator] applies the same bar to the radar's speed
         *  reading for the ride's passed count, and to the speed its distance
         *  integrates, the eBike's while fresh, else the radar's, which a
         *  speed at or below it does not add to
         *  (`theRadarsStationaryFloorAddsNoDistance`,
         *  `oneStepAboveTheFloorIsRidden`,
         *  `theStationaryBarAppliesToTheSpeedGiven`), and [ClosePassDetector]
         *  drops a pass whose rider speed where the car drew level is at or
         *  below it (`a car that draws level once the rider has stopped is not
         *  a close pass`), while the beeps use the eBike's stop signal when
         *  there is one. */
        const val STATIONARY_MS_THRESHOLD = 0.5f

        /** Lateral-absurdity veto: a target with RAW lateral offset beyond
         *  this leaves the close set for that frame, and so both the tier
         *  beeps and urgent evaluation. On a straight road it is off the
         *  rider's road, since a full carriageway is ~7 m; vehicles on
         *  parallel streets have fired tier beeps at raw rx 13-22 m in ride
         *  captures. Mid-turn a real car behind can read past it, which costs
         *  that car the close set while it does, and its sustain if it is out
         *  for longer than one frame (`one off-road reading does not silence
         *  a real car for the rest of its approach`). Fails open
         *  on a [Vehicle.lateralUnknown] frame (`off-axis veto fails open on
         *  lateral-unknown frames`). Raw (the sensor's own reading) because a
         *  physical-plausibility veto must not depend on rider configuration:
         *  the mount-offset translation is centimetres against a 10 m bar. An
         *  order looser than any lane-discrimination gate on purpose: this
         *  never judges lane position. [RideStatsAccumulator] reads it as the
         *  bar for a vehicle seen ahead to count as passed
         *  (`aVehicleSeenAheadButFarToTheSideIsNotPassed`). */
        const val RX_ABSURD_M = 10f

        /** Along-road distance (m) within which the closest car fading while
         *  the rider moves counts as a pass: the radar often drops a car as it
         *  draws level instead of reporting it level. An allowance, not a
         *  measurement. A car fading further back may have turned off or
         *  dropped out while still behind, so it is not a pass. A car that
         *  drew level can also pass again once it is seen more than this far
         *  back ([passedCars]), and with no movement signal a fade within it
         *  lets the floor lapse announce a car heard before
         *  ([lapseAfterNearFade]), so moving it moves all three. It also sets the
         *  ride's passed figure in [RideStatsAccumulator]
         *  (`aVehicleLostFurtherBackIsNotPassed`). */
        const val PASS_FADE_MAX_M = 3

        /** How long the track list must hold no car heard at or above the
         *  floor, nor the urgent's trigger car, before the floor lapses,
         *  where the rider's movement is unknown. On the legacy stream a
         *  track stays in the list for [RadarV1Decoder.STALE_MS] after its
         *  last report, so the count drops that much later again. Counted
         *  over frames: see [FRAME_GAP_MAX_MS]. A design choice that favours
         *  announcing a car, not a measurement of how long a radar loses a
         *  car. */
        const val FLOOR_LAPSE_MS = 2_000L

        /** Sentinel for [lastNotStationaryAtMs] meaning "no `decide()`
         *  call has yet been processed this session". The first call
         *  replaces it with `nowMs` so dwell starts counting from there.
         *  Cannot reuse the `Long.MIN_VALUE / 2` idiom that [lastBeepAtMs]
         *  uses: `nowMs - Long.MIN_VALUE / 2` overflows positive on the
         *  first call and would satisfy `>= stationaryDwellMs`
         *  immediately, silencing the first beep. */
        private const val NOT_INITIALIZED: Long = Long.MIN_VALUE

        /** Divisor for the close-set exit-hysteresis distance band: a track
         *  already in the close set stays until `distanceM` exceeds
         *  `alertMaxM + alertMaxM/`this. 10 gives a 10% band (3 m at the
         *  common alertMaxM=30), comfortably wider than the radar's ~1 m
         *  edge jitter without reaching for cars meaningfully past the
         *  rider's configured alert envelope. For alertMaxM < 10 the integer
         *  band is 0 (exit reverts to the hard alertMaxM); the clear-grace
         *  still absorbs single-frame flaps in that degenerate range. */
        private const val CLOSE_EXIT_HYSTERESIS_DIVISOR: Int = 10

        /** Longest gap between two [decide] calls that the clear grace and
         *  the floor's [FLOOR_LAPSE_MS] count across. A longer one restarts
         *  both on the frame that ends it, so each needs its full time of
         *  frames after the gap; a gap of exactly this length does not (`a gap
         *  of exactly the bound does not restart the grace`, `a gap one
         *  millisecond over the bound restarts the grace`,
         *  `AlertDeciderFrameGapTest.aGapOfExactlyTheBoundDoesNotRestartTheLapse`,
         *  `aGapOneMillisecondOverTheBoundRestartsTheLapse`). Sized from the decoder's own limit for
         *  how long a moving car may go unreported before it is dropped
         *  ([RadarV2Decoder.STALE_MOVING_MS]): a longer gap is a stretch the
         *  app cannot vouch for. Its own value so that tuning the decoder
         *  does not move it; re-check it if that limit changes. The legacy
         *  stream keeps a track for [RadarV1Decoder.STALE_MS], so this is the
         *  V2 limit, the stricter of the two.
         *
         *  A stated limit: a legacy unit sending payloads more than this far
         *  apart gets no all-clear at all, since every gap restarts the grace
         *  (`RadarV1SafetyTest.aLegacyUnitUpdatingLessOftenThanTheGraceBoundGetsNoAllClear`).
         *  At the heartbeat rate the protocol notes observe, about 7 Hz, it
         *  sounds 2 s after the track ages out
         *  (`RadarV1SafetyTest.theAllClearSoundsOnTheHeartbeatTwoSecondsAfterTheTrackAgesOut`). */
        private const val FRAME_GAP_MAX_MS = 800L

        /** Consecutive frames a track must be ABSENT from the close set before
         *  its sustain counter is reset. 2 = a single missed frame (one dropped
         *  BLE notification) is tolerated; the second consecutive miss resets.
         *  See [framesSinceLastSeen]. [W8] */
        private const val GRACE_MISS_FRAMES: Int = 2

        /** Mini-dwell for the imminent-impact override path. Much
         *  shorter than [stationaryDwellMs] (which exists to skip
         *  rolling stops mid-turn for the ordinary-Beep suppress
         *  path). 500 ms is long enough to absorb single-frame
         *  radar bike-speed noise and 200-400 ms mid-turn speed
         *  dips, short enough that a rider decelerating into a
         *  junction with a closing vehicle gets the urgent tone
         *  well within the time-to-collision window for the gate
         *  (closing ≥ 6 m/s AND TTC ≤ [TTC_GATE_SECONDS] AND distance
         *  ≤ alertMaxM). Counts across a gap in the frames, deliberately
         *  (`theUrgentMiniDwellCountsAcrossAGapByDesign`). */
        const val URGENT_OVERRIDE_DWELL_MS = 500L

        /** Time-to-collision threshold (seconds) for the TTC gate, the
         *  imminent-impact override's one kinematic test. It alone covers
         *  the near third at the floor speeds at every slider distance
         *  (`a near-third car at the floor closing speed fires the urgent
         *  at every slider distance`), so do not shorten it, or move
         *  either closing floor, without re-running the corpus replay.
         *  Set toward the lower end of the automotive
         *  forward-collision-warning range (Mercedes Pre-Safe, Volvo RCW,
         *  NHTSA Burgett & Carter warn at 2.8-4 s), and that range
         *  assumes a driver who only has to brake. A stopped or crawling
         *  cyclist's evasive action (dismount, step aside, brace) is slower,
         *  so the rider needs at least that much lead, not less. Raising 2.0 -> 3.0 s was
         *  validated on a 105-ride corpus replay: it added urgent beeps
         *  only on genuinely-close encounters (got-close precision 86%
         *  vs 90% at 2.0 s; every new alarm on a previously-silent ride
         *  was a real 1-4 m pass), so the wider window does not
         *  degenerate into beep noise. The 6 m/s closing floor filters
         *  slow-queue traffic; the alertMaxM distance ceiling caps the
         *  reach, so a larger value is a near-no-op (6 m/s x ~3.3 s
         *  already hits the 20 m window). */
        const val TTC_GATE_SECONDS = 3.0f

        /** Minimum closing speed (m/s, positive = approaching) for the
         *  TTC gate on the stationary path: 6 m/s (~22 km/h), a vehicle
         *  still at urban cruising speed, not braking for the queue. Anything
         *  lower catches queueing traffic merging into a stopped rider, where
         *  the driver is clearly tracking and braking. Pinned at the boundary
         *  (`ttc gate closing floor inclusive at 6 m_per_s`, `urgent override
         *  does not fire at half-quantum below threshold`) and across the
         *  slider (`a near-third car at the floor closing speed fires the
         *  urgent at every slider distance`). */
        const val TTC_GATE_CLOSING_FLOOR_MS = 6f

        /** Rider speed (km/h) at or below which the imminent-impact
         *  override is also evaluated while MOVING (when the rider has
         *  not satisfied the stationary mini-dwell and the Settings
         *  toggle is on). The justification is relative-doppler
         *  semantics, not "escape options": decoded closing speed is
         *  measured relative to the rider, so the same closing floor
         *  means a much faster absolute vehicle when the rider is slow.
         *  At <= 15 km/h a [URGENT_MOVING_CLOSING_FLOOR_MS] closer is a
         *  ~50+ km/h vehicle bearing down on a slow or decelerating
         *  rider; at 25 km/h rider speed the same floor would catch
         *  ordinary overtakes. Deliberately its own constant - NOT a
         *  reuse of [SPEED_AWARE_COOLDOWN_SLOW_KMH] - so cooldown-band
         *  tuning can never silently move a safety gate. */
        const val URGENT_MOVING_MAX_KMH = 15f

        /** Closing-speed floor (m/s, positive = approaching) of the TTC
         *  gate when it opened via the moving path; the stationary path
         *  keeps [TTC_GATE_CLOSING_FLOOR_MS].
         *  Corpus-tuned over 105 ride captures: at the
         *  stationary 6 m/s floor the moving extension fired roughly
         *  once per ride, dominated by routine 35-45 km/h overtakes of
         *  a slow rider; at 10 m/s it fires ~4-5 times per week, all on
         *  genuinely fast closers, while still catching the motivating
         *  decelerating-into-junction truck pass. Sits on the radar's
         *  0.5 m/s speed quantum like the stationary floor (raw -20 =
         *  -10.0 m/s fires; raw -19 = -9.5 m/s does not). */
        const val URGENT_MOVING_CLOSING_FLOOR_MS = 10f

        /** Bike speeds below this (km/h) double the [minBeepGapMs]
         *  cooldown. Slow urban crawl is where flapping beeps come from
         *  as the queue creeps forward; the wider gap damps the residual
         *  re-statements the cooldown still governs (tier raises bypass
         *  it since E1, so this no longer delays a genuine escalation). */
        const val SPEED_AWARE_COOLDOWN_SLOW_KMH = 15f

        /** Floor (m/s) on the rider speed used to size the post-turn
         *  clear-deferral tail. The tail is follower distance over rider
         *  speed - the time the car behind needs to traverse the corner
         *  the rider just did - and a stopped or crawling rider would
         *  otherwise divide by (near) zero and defer indefinitely.
         *  1.5 m/s (~5 km/h, walking pace) keeps the tail finite while
         *  still stretching it for a slow rider, whose follower
         *  genuinely takes longer to come round the corner. */
        const val TURN_TAIL_MIN_SPEED_MS = 1.5f

        /** Lower clamp (ms) on the adaptive post-turn tail. Even a
         *  close follower takes a couple of seconds to clear the corner
         *  and be reacquired by the rear cone; anything shorter would
         *  let a tight, fast corner fire the all-clear while the car is
         *  still mid-bend. */
        const val TURN_TAIL_MIN_MS = 3_000L

        /** Upper clamp (ms) on the adaptive post-turn tail. Matches
         *  [TurnStateDecider.HOLD_MS]: a follower that has not
         *  reappeared 10 s after the rider straightened has genuinely
         *  turned off, and holding the all-clear longer would erode
         *  trust in the cue on every real departure at a junction. */
        const val TURN_TAIL_MAX_MS = 10_000L

        /** Bike speeds above this (km/h) halve the [minBeepGapMs]
         *  cooldown. Reaction time at 30 km/h is roughly half what it is
         *  at 15 km/h, so the residual (non-escalation) cooldown re-arms
         *  proportionally faster; tier raises themselves bypass the
         *  cooldown entirely since E1. */
        const val SPEED_AWARE_COOLDOWN_FAST_KMH = 25f

        /** Maximum |rangeXm| (m) an urgent candidate may sit off-axis on
         *  the firing frame. 6 m is just under two UK lane widths
         *  (~3.65 m each): rear-cone traffic that can reach the rider
         *  within the <= 3 s TTC window cannot be two lanes to the side,
         *  and the margin absorbs any residual error from the
         *  mount-offset setting plus a genuine same-lane offset. Ride
         *  evidence: parallel-street artefacts fired from 7-33 m
         *  off-axis while the closest genuine urgent candidates all
         *  read within ~3 m. */
        const val URGENT_LATERAL_MAX_M = 6f

        /** Lateral offset (m) with three jobs, so moving it moves all three.
         *  It is the newest measured sample's bar below which a stale
         *  fallback fit may not veto ([PassFit.FreshOverride], the fail-open
         *  that fires the cue for a car swinging into the rider); the bar at
         *  or above which a candidate with no confident fit is held by the
         *  Experimental wait ([URGENT_UNCONFIDENT_WAIT_MS]); and, under
         *  [PassScoring.RADAR_POINT] only, the predicted-pass veto's
         *  threshold. Deliberately loose - a dead-centre threat must never be
         *  vetoed, so it must exceed the residual error of the mount-offset
         *  setting plus fit noise with margin. [DEFAULT_PASS_CLEARANCE_M] is
         *  the veto threshold that ships. */
        const val URGENT_PASS_LATERAL_MIN_M = 2.5f

        /** How long the Experimental wait holds an urgent candidate with no
         *  confident fit that is already [URGENT_PASS_LATERAL_MIN_M] or more
         *  to the side. This is the wait, not the delay a rider can feel: a
         *  cue held here can land later still if the episode pacing or a
         *  maturing fit intervenes.
         *
         *  Measured on ride recordings at 300 ms, 500 ms and 1 s. At 300 ms
         *  no car that came within 2 m of the radar lost its cue, though one
         *  that passed 2.2 m away did, and some close ones were warned up to
         *  about 0.7 s later. From 500 ms up the wait silenced cars that came
         *  within 2 m, and so did extending it to near-centre fail-open
         *  candidates ([PassFit.FreshOverride]) at any length. Do not lengthen
         *  it or widen its scope without a fresh corpus replay. */
        const val URGENT_UNCONFIDENT_WAIT_MS = 300L

        /** How far the bike reaches in front of and behind the radar. The
         *  radar sits on the seatpost, so the machine extends well past it
         *  forward and a little aft, and a converging vehicle reaches the
         *  front wheel first.
         *
         *  A conservative estimate for one bike, not a measurement and not a
         *  spec figure. Erring long is the safe direction: over-stating the
         *  reach lowers the scored clearance, so the error fires cues rather
         *  than silencing them. A radar mounted somewhere other than the
         *  seatpost - a rack, a saddlebag - has a different fore/aft split
         *  and this does not adapt to it; the lateral mount offset is
         *  configurable ([data.Prefs.radarLateralOffsetCm]) but the
         *  longitudinal span is not. */
        const val BIKE_AHEAD_OF_RADAR_M = 2.0f
        const val BIKE_BEHIND_RADAR_M = 0.5f

        /** Default clearance (m) from the bike's CENTRELINE that a predicted
         *  pass must keep, anywhere along the bike, before the imminent-impact
         *  cue is vetoed. Subtract the half-width at the bars to read it as
         *  clearance from the bodywork. Rider-configurable between
         *  [MIN_PASS_CLEARANCE_M] and [MAX_PASS_CLEARANCE_M].
         *
         *  **The hazard this number carries.** The veto acts on a fitted
         *  intercept, not a measurement, so intercept error - fit noise over a
         *  short approach span, plus whatever the mount-offset setting leaves
         *  behind - can score a vehicle wider than it really passes and veto a
         *  genuinely close one. Lowering this value widens the veto, and so
         *  spends the margin that absorbs that error. A corpus replay samples
         *  the error; it does not bound it.
         *
         *  **Do not lower the default without a corpus replay at the
         *  candidate value.** [CorpusReplayGate] passes no clearance to the
         *  decider, so it replays the default only (no capture header records
         *  the rider's setting); judging another value means changing the
         *  replay to pass it. The corpus is private ride data, so it is not in
         *  this tree and CI never replays it (the gate assume-skips without
         *  one). The in-repo cue-ledger fixture shows the setting moving its
         *  urgents ([CueLedgerReplayTest.theNarrowestPassClearanceMovesOnlyTheUrgents]
         *  and [CueLedgerReplayTest.theWidestPassClearanceMovesOnlyTheUrgents]),
         *  but its few urgent windows cannot judge a new default. A rider may
         *  of course set it lower; the setting is theirs, and the helper text
         *  says which way it trades. */
        const val DEFAULT_PASS_CLEARANCE_M = 1.5f

        /** Bounds for the rider-set clearance, kept beside the default so the
         *  three cannot drift apart across files. The bottom reaches the
         *  predicted-hit path (a fitted line crossing the centreline inside
         *  the bike scores zero), which only changes an outcome below a metre;
         *  the top is at least as cautious as [PassScoring.RADAR_POINT] at
         *  [URGENT_PASS_LATERAL_MIN_M]. The envelope's clearance is a minimum
         *  over a span that contains the radar point, so it never scores a
         *  vehicle wider than the radar point does; `a track converging onto the
         *  front wheel fires though it clears the radar` and `the rear of the
         *  bike counts too` pin the two ends, and `the top of the slider is no
         *  less cautious than radar-point scoring` pins the top above the
         *  threshold. */
        const val MIN_PASS_CLEARANCE_M = 0.5f
        const val MAX_PASS_CLEARANCE_M = 3.0f

        /** Range (m/s) of the closing-speed ceiling a rider can set. Above the
         *  rider's ceiling a target is treated as a radar glitch: no beep and
         *  no urgent cue, though it is still drawn and still holds back the
         *  all-clear. Phantoms seen in captures have read 33.5-47 m/s, held
         *  nearly unchanged across frames.
         *
         *  **There is no ceiling unless the rider sets one, deliberately.** A
         *  real vehicle closing faster is silenced too, and it is the closer a
         *  warning matters most for; the phantoms behind these values
         *  come from one rider's roads. Do not restore a default.
         *  `AlertDeciderClosingCeilingTest` ("omitting the ceiling applies no
         *  limit") and `PrefsTest` pin it; the same test class pins the
         *  boundary (strictly faster), that a phantom changes nothing about a
         *  real car's cues, and that it still holds back the all-clear.
         *
         *  [ClosePassDetector.PEAK_CLOSING_MAX_MS] reads [MIN_CLOSING_CEILING_MS]
         *  as the always-on bound on a close pass's closing speed and the
         *  ride's figures (`thePeakBoundIsThirtyFiveMetresPerSecondInclusive`). */
        const val MIN_CLOSING_CEILING_MS = 35f
        const val MAX_CLOSING_CEILING_MS = 50f

        /** Minimum samples in a track's lateral history before its
         *  predicted-pass intercept is trusted. */
        const val URGENT_PASS_FIT_MIN_POINTS = 5

        /** Minimum approach span (max - min distanceM, metres) the
         *  history must cover before the intercept is trusted; an
         *  extrapolation from a narrow distance band amplifies the
         *  radar's ~1 m lateral jitter into metres at distance 0. */
        const val URGENT_PASS_FIT_MIN_SPAN_M = 6

        /** Cap on stored lateral samples per track. Samples are deduped (a
         *  repeat of the tail refreshes its timestamp), so this counts
         *  DISTINCT measurements - several seconds of approach at the
         *  radar's target cadence, deep enough that the fallback fit still
         *  sees the run's spread after the track bunches near the pass
         *  point. Staleness inside this window is handled where it can do
         *  harm: the fallback fit may only veto with corroboration from the
         *  newest sample (see [predictedPassFit]). Swerve reactivity is not
         *  governed by this cap but by [URGENT_PASS_RECENT_FIT_WINDOW]. */
        const val URGENT_PASS_HISTORY_MAX = 48

        /** Newest samples the primary pass-prediction fit uses. Kept
         *  short so a genuine swerve toward the rider shrinks the
         *  predicted offset and re-arms the cue within a couple of
         *  frames; the full retained history is consulted only when
         *  this window is too span-poor to judge. */
        const val URGENT_PASS_RECENT_FIT_WINDOW = 12

        /** Sighting gap (ms) that resets a track's lateral history. The
         *  radar reuses track ids; a gap this long means the id came
         *  back as a different car, and stitching the runs together
         *  would corrupt the fit. Matches the segment-split heuristic
         *  used in the offline capture analysis. */
        const val URGENT_PASS_HISTORY_RESET_MS = 1_500L

        /** How long a fit may go without a fresh lateral SAMPLE before it stops
         *  being trusted. The radar drops lateral for a track it still reports,
         *  and those runs outlast [URGENT_PASS_HISTORY_RESET_MS], so presence
         *  alone has to keep the history alive - but a frozen fit that never
         *  expires vetoes a car swinging into the rider for its whole approach.
         *
         *  **This WIDENED the fail-closed window rather than narrowing it, and
         *  that is the number to know before touching it.** The fit used to
         *  expire [URGENT_PASS_HISTORY_RESET_MS] after its newest measured
         *  sample whatever the track was doing, so a car measured wide that
         *  then converges unmeasured was vetoed for at most 1.5 s. It is now
         *  vetoed for up to 3 s. Lowering this back toward 1.5 s is therefore
         *  reverting, not tightening.
         *
         *  What refreshes it is a sample reaching the deque, and a repeat of an
         *  unchanged measured value does that too (see [updateLateralHistory]'s
         *  dedupe), so a track the decoder is re-emitting from held values can
         *  outlive the cap. No such track can clear the urgent closing floors,
         *  and the reason is two constants in another class rather than
         *  anything here: [RadarV2Decoder.STALE_MOVING_MS] prunes a track
         *  closing faster than [RadarV2Decoder.MOVING_SPEED_MS] after 800 ms,
         *  far inside this cap, so only a track at or below 1 m/s can survive
         *  on repeats, and 1 m/s clears neither the 6 m/s nor the 10 m/s floor.
         *  Raise either of those and this sentence silently becomes false.
         *
         *  Measured over the ride corpus, with the decoder letting a
         *  lateral-unknown run continue past the range gate, two run lengths
         *  exist and only one of them is what this cap sees. Consecutive raw
         *  zero-lateral frames on one track, with a track absent past the
         *  decoder's moving-stale window counted as a new one: ninety-ninth
         *  percentile 1.7 s, longest 2.8 s. The decoder's own
         *  [Vehicle.lateralUnknown] run, which is what actually ages a fit
         *  here, ran to 7 s on those rides and has no ceiling, because a slow
         *  track survives [RadarV2Decoder.STALE_PARKED_MS] between sightings
         *  and the flag carries across the gaps. Every run past this cap in
         *  that corpus,
         *  208 of 1341 over 207 captures, was a track closing at 1 m/s or
         *  less, never nearer than 70 m, with no frame that could arm either
         *  urgent path. So on those rides the cap expiring mid-run lifted no
         *  veto on a car that could fire, and the number is defended by the
         *  paragraph above rather than by run length alone. Both sides of the
         *  bound are pinned by `AlertDeciderPassHistoryLifetimeTest` ("the cap
         *  is measured from the last MEASURED frame, on both sides of it"),
         *  because a cap between the durations the other tests drive would
         *  fail open on the longest measured raw runs with nothing red. */
        const val URGENT_PASS_UNMEASURED_MAX_MS = 3_000L

        /** Quiet gap (ms, no urgent-qualifying target) after which the
         *  urgent episode lapses and the next fire is a fresh first
         *  warning. Longer than the widest inter-car gap observed inside
         *  a captured platoon storm (~4.9 s), so a light-released
         *  stream stays one episode; far shorter than the lull between
         *  genuinely separate encounters (38 s in the same capture). */
        const val URGENT_EPISODE_GAP_MS = 6_000L

        /** Pacing (ms) for urgent re-fires within one episode. The cue
         *  still repeats while an imminent condition is held - the
         *  alarm-standards pattern - but at a rate a rider can parse:
         *  a true stationary-rider threat resolves (impact or pass)
         *  within ~4 s of first qualifying, so 3 s yields the initial
         *  warning plus at most one repeat per real threat, while a
         *  platoon storm collapses from one volley per car to one cue
         *  per pacing window. Aligned with [TTC_GATE_SECONDS]. */
        const val URGENT_EPISODE_REPEAT_MS = 3_000L

        /** Closing-speed margin (m/s) over the episode's peak that lets a
         *  candidate bypass the episode pacing: closing this much faster
         *  than anything already observed this episode is new severity, not a
         *  re-statement (IEC 60601-1-8 "new condition overrides pause").
         *  2 m/s = 4 radar quanta - real, not jitter. */
        const val URGENT_NEW_THREAT_CLOSING_DELTA_MS = 2f
    }
}
