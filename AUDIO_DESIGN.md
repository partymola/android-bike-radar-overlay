# Audio design

This document explains the reasoning behind the app's alert audio: why the
cues are shaped the way they are, and which rules a contributor must not quietly
undo. The per-cue specifics live in the KDoc of `AlertBeeper.kt`,
`AlertDecider.kt`, and `RadarDropDecider.kt`, kept next to the code so they stay
in sync. This file carries the cross-cutting model that no single class holds:
what each cue is for, how the cues relate, and the perceptual constraints they
all answer to.

Audio is the primary interface. The rider's eyes are on the road, so the screen
overlay is secondary support; the sound is what keeps the rider aware and warns
of a threat. That framing drives every decision below.

## The listening environment

The design target is a rider in city traffic under a helmet, with wind noise at
speed, possibly with music or a podcast playing. Two consequences follow and
recur throughout:

- **Fine pitch is unusable.** Under that noise load a rider cannot reliably tell
  a rising two-note motif from a falling one, or resolve a carrier that differs
  by a few Hz. Information therefore lives in **count**, **timing**, and
  **timbre-class** (a whole band of sound), never in a melody or a fine pitch
  step. This is the rule the whole vocabulary is built on.
- **The low band is masked.** Traffic and wind put their energy low in the
  spectrum, so a low-pitched cue is swamped above roughly 25 km/h and only lands
  at a red light. Cues that must carry at speed sit clear of that mask.

## The three buckets

Every audible thing the app produces belongs to one of three buckets. The bucket
defines *delivery* (when it plays and how insistently), not timbre.

### 1. Awareness while riding

The 1-2-3 close-pass beeps. These paint the ambient traffic picture behind the
rider: something is near, nothing more. **They demand no action.** The rider
hears them often, and that is fine; they are a background sense of what is
around, like mirror glances made audible.

The beep tier (one, two, or three pulses) encodes the **distance band** of the
closest vehicle behind, and nothing else.

**Why tier must never encode speed or urgency.** This was tried and reverted. A
rider hears the near-tier beeps constantly, so the count channel's salience
saturates: the rider cannot hear the *absence* of the lower rungs, and a
three-beep cannot function as "pay attention" when three-beeps happen all the
time. Promoting a fast far-away closer to the top tier also makes the ambient
picture lie: it announces "someone is right behind" when the car is 25 m back.
Urgency has its own channel (bucket 2). Speed already lives in the escalation
**cadence**: a fast closer walks 1-2-3 in a couple of seconds, a slow one over
fifteen. Any future "make a fast closer more salient" work belongs in the timing
channel, never in relabeling the count. A design review that reasons about tier
salience as an absolute ladder ("higher tier = more warning") has missed this;
model the rider's contextual frequency of each cue instead.

Each tier also carries its own **rhythm** as a redundant fingerprint of the same
distance band: the two-pulse tier is a calm slow pair, the three-pulse tier a
tight triplet, so the rider tells them apart by rhythm as well as by count under
load. The rhythm is a second read on distance, not a speed code.

### 2. Urgent action

Attend now, in-ride. Two members, each with its own timbre-class so they are not
confused with each other or with the awareness beeps:

- **Imminent impact (`UrgentApproach`).** A collision-course geometry: a vehicle
  closing fast on an impact line while the rider is stationary or slow. It plays
  a four-pulse burst on a higher carrier that **looms** - each pulse louder than
  the last and the gaps accelerating - so the sound perceptually rushes at the
  rider. A looming-intensity envelope shortens brake reaction time (Gray,
  "Looming Auditory Collision Warnings for Driving", Human Factors 2011); the
  effect is carried by loudness and tempo, with no pitch motif.
  It is told apart from a three-beep by count and cadence, not pitch.
- **Radar link dropped.** When the rear-radar link dies mid-ride the overlay
  freezes on its last frame, so a dead radar looks identical to a clear road.
  Silence would be a lie, so the loss is announced by sound: a status-class
  three-pulse. Because this one has a screen consequence the rider might act on
  (reconnect the radar), it also gets a screen banner; a persistence option
  exists for riders whose only rear sensor is the radar. A ride the radar never
  joined gets the same three-pulse, because the rider's remedy is the same. It
  needs an eBike: once the bike has shown the rider riding for 90 s with no
  radar up (longer when the rider has raised the parked reconnect interval; see
  `RadarLinkCoordinator.noRadarGraceMs`), the three-pulse sounds at most three
  times a ride, with its own banner. A lock ends a ride, so riding on after one
  starts the count again. Once it has sounded, the "back" pulse plays when the
  radar arrives.

### 3. End of trip

Anything that can wait. The in-ride audio channel is reserved for live threats,
so non-safety equipment state is not spoken while riding; it surfaces on an
attention surface after the ride instead. The deliberate exceptions are the two
light-failure alerts, a notification and a short tone each, which come mid-ride
so the rider can check the light at the next stop. Each alert and tone waits
for any cue, pause or call in the way to end
(`RadarLinkSetupJobTest.threeUnansweredTriesOnAStreamingLinkReportTheFailure`,
`RadarLinkTailLightAutoModeTest.anAutoModeWriteTheRadarRefusesIsJournalledAsRefused`,
`RadarLinkTailLightReportTest.aHeldFailureIsPostedSilentlyThenAgainWithItsTone`, and below). The canonical
example is the radar's battery being dangerously low **when the radar did not
actually die during the ride**: the rider can charge it tonight, so a mid-ride
beep would only add noise to the awareness channel and train the rider to tune
the channel out. (If the radar actually dies, that is a bucket-2 event and the
drop cue covers it.)

## Encoding rules

The status timbre-class (radar drop and reconnect) sits
on a single mid carrier around 900 Hz. That band was chosen deliberately: an
earlier, lower status band sat inside the traffic and wind mask, so "your radar
dropped" was inaudible above about 25 km/h. Lifting the whole class into the
roughly 800-1000 Hz window - still a full class below the sharp threat beeps -
makes the status cues carry at speed. This is a timbre-class move (a band shift),
not a fine-pitch distinction; within the class the cues are separated by
**count**:

| Cue | Bucket | Carrier | Shape |
|-----|--------|---------|-------|
| Close-pass beep, tier 1/2/3 | Awareness | 3200 Hz | 1 / 2 / 3 sharp pulses, per-tier rhythm |
| Imminent impact (`UrgentApproach`) | Urgent | 3800 Hz | 4 looming pulses (rising loudness, accelerating gaps) |
| Radar dropped | Urgent | ~900 Hz | 3 pulses |
| Radar reconnected | End of drop episode | ~900 Hz | 1 pulse |
| All clear | (road empties) | 1100 to 700 Hz | two-tone descent |

The status cues share one carrier and are read purely by pulse count: one for
reconnect, three for drop. The all-clear is its own class (a
falling glide, never a status carrier), and it is never allowed to overlap a beep
on the speaker.

## Parsimony

Fewer, more meaningful cues beat a stream of them. A rider who hears a cacophony
of beeps stops hearing any of them ("my brain just tunes out"), which is the
classic alarm-fatigue failure and the opposite of a safety feature. The awareness
channel is therefore managed with **episode semantics** rather than a beep per
radar frame:

- A beep describes the **closest** threat only. A new vehicle entering the close
  set further back than the closest is silent; piling a beep on a farther car
  while a closer one is already being announced adds noise, not information.
- **Re-trigger suppression.** Once the app has beeped for a given track at a
  given tier it does not beep again for that same track at that same tier.
  Distance jitter that flaps a car across a tier boundary does not re-fire.
- **The next car once the closest changes.** When a different car becomes the
  closest behind the rider, because the previous one passed, faded or was
  overtaken by it, that car is announced at its own tier unless it has already
  been heard at it. A car overtaking the one the rider heard about is the car
  the rider cannot see, so it is announced even at the same tier, and after a
  pass the car still behind is announced even if it was heard before.
- **No lower count without a pass.** A lower count about another car sounds
  like the close car dropping back, so it is held back until the closest car
  passes the rider. A pass is the closest car drawing level with the rider, or
  fading within 3 m along the road while the rider is known to be moving.
  The radar often loses a car drawing level there; it can also lose one there
  that is still behind, and the allowance accepts that. None of these is a
  pass: another car drawing level, a fade at a stop or with no speed reading,
  or a track the born-close ghost filter (`BornCloseGate`) is still holding
  back. After a pass the next car is announced at its own tier, a 2 after a 3
  included. Otherwise a car further back stays silent until it reaches the
  highest tier heard since the last pass or all-clear, or the lapse below.
- **A car passes once.** The radar can read a car level with the rider as
  behind them again for a moment, then level again. While that car stays on
  the radar, is not seen more than 3 m back and is not announced again
  itself, by a beep or the urgent warning, its going by again is not a pass:
  the car behind is not announced a second time and the count last heard
  still holds (`a car drawing level twice is one pass`, `a car heard behind
  still holds the band when the passed car draws level again`, `a passed car
  that is announced again passes again`, `a passed car that sets off the
  urgent warning passes again`).
- **With no movement signal, the count can drop.** With no speed reading and
  no eBike data, as on a range-only radar without an eBike, a pass cannot be
  told from a car going quiet. Once neither a car heard at that count or above
  nor the car that last set off the urgent warning has been on the radar's
  track list for 2 s, the next car is announced at its own tier, unless it has
  already been heard at it. If the closest car was lost within 3 m along the
  road after the last such car (one heard at that count or above, or the car
  that last set off the urgent warning) left, or after the last beep, it may
  have passed the rider, so the next car is announced even if it has been
  heard at its own tier, as after a pass, though the loss is still not taken
  as a pass. The car lost need not be one heard at that count. A ghost the
  born-close filter is holding back does not count, and
  neither does a loss once the rider's movement has been known since it. This
  favours announcing a car over keeping the count from dropping. The 2 s are
  counted over radar updates, like the all-clear grace below: after more than
  800 ms with none, they start again on the next one
  (`AlertDeciderFrameGapTest`). While such a car is still
  tracked, or whenever the rider's movement is known, moving or stopped, a
  lower count stays held back.
- A short cooldown collapses a burst of triggers into one beep at the closest
  urgency, so a multi-vehicle scene does not machine-gun the rider. The one
  exception is a genuine tier *raise* (the closest car got closer), which is real
  new information and fires immediately rather than being swallowed by the
  cooldown window.

Parsimony has one hard exception, the **false-clear asymmetry**. A *false*
all-clear - telling the rider the road is clear when a car is still behind - is
the cardinal sin: it actively invites the rider to move into danger. A *delayed*
or absent all-clear is merely mild: the rider simply has not yet been told the
road cleared, and no harm follows. The two errors are not balanced, so the
all-clear is tuned conservatively toward silence. Concretely, the all-clear is
gated on whether any vehicle is *physically* behind in range (the raw radar read,
including a matched-speed follower or one that briefly dropped and returned under
a new identity), not on the managed beep-path set, and it must hold for a grace
period before it chimes. A car that genuinely leaves clears after the grace; a
follower sitting in the blind spot never produces an all-clear. The grace is
counted over radar updates: when no radar update reaches the alert logic for
longer than 800 ms, the grace starts again on the next one, because nothing was
reported in between (`a gap in the frames longer than the bound restarts the
grace`).

The urgent-impact override runs on its own path, independent of the beep
cooldown, but it has its own parsimony: **episode pacing**. Urgent sightings
close together in time belong to one episode, and within an episode the cue
fires once and then repeats at a steady pace rather than once per car - a
platoon of successive impact-line vehicles is one sustained situation, not
five separate emergencies, and machine-gunning the strongest cue in the
vocabulary would burn its meaning fastest of all. A markedly faster new
closer bypasses the pacing (that is genuinely new information), and a lapse
in urgent sightings ends the episode so the next threat fires immediately.

## When the audio steps back

Four states quiet or reshape the audio, by design:

- **Pause.** When the rider pauses alerts, every in-ride cue stays silent until
  the pause expires or they resume: the beeps, the all-clear, the imminent-impact
  cue, the radar-drop cue and the reconnect pulse. No in-ride cue overrides a
  pause, the imminent-impact cue included. The overlay still shows traffic, but the
  dead-radar banner is hidden too. Resuming starts the beep logic afresh, so a
  car still behind is announced if it would be announced now, rather than held
  silent by what was heard before the pause. If a drop cue sounded before the
  pause and the radar came back during it, the reconnect pulse plays when the
  pause ends: late, but true, and it answers the drop cue the rider last heard.
  A drop still under way when the pause ends is announced then. A drop that
  starts and ends inside the pause is never announced, and a second drop that
  starts inside it gets its own cues rather than the first one's count. The
  tests are `pausingSilencesTheAlertsAndResumingReannouncesTheCarBehind`,
  `theFramesAPauseSilencesSoundTheUrgentCueUnpaused`,
  `aPauseSilencesADropCueThatWouldOtherwiseSound`,
  `aRadarBackDuringAPauseIsAcknowledgedWhenThePauseEnds`,
  `aDropThatStartsAndEndsInsideAPauseIsNeverAnnounced` and
  `aSecondDropInsideThePauseStartsItsOwnCues`.
- **Media ducking.** Each cue requests transient audio focus so a podcast or
  music ducks for the cue and restores afterward. Back-to-back cues hold the duck
  across the burst rather than ducking and un-ducking between pulses.
- **Media-volume floor.** Independently of the app's own volume setting, every
  cue briefly lifts the system alarm stream to a floor a few steps above the
  rider's current *media* volume, without ever turning the alarm stream *down*
  below the rider's own preset. A rider listening to a loud podcast but with a
  quiet alarm slider would otherwise hear a safety alert too faintly. The rider's
  own media level is used as a proxy for how loud the environment is; there is no
  microphone and no privacy cost. It is best-effort (some devices reject volume
  writes from a background service, which is fine, the app-level gain still
  plays) and burst-scoped (lifted once, restored once, and repaired when the
  ride service next starts if a process death leaks the lift).
- **In-call suppression.** While a phone or VoIP call is active the cue's audio
  path is skipped entirely; the visual overlay still fires. It is shown even
  while another app holds it hidden, since it is then the only warning the app
  can give, and the hold applies again after the call
  (`aCallPutsAHeldOverlayBackAndTheHoldResumesAfter`,
  `aVoipCallAlsoPutsAHeldOverlayBack`). This is non-negotiable and has no
  settings toggle. Alarm-usage audio behaves unpredictably across devices while
  a call routes the output, and preserving call audio integrity outranks a beep
  the rider would struggle to act on mid-call anyway.

**The tail-light failure's alert and tone wait for cues, a pause and a
call.** When the radar refuses a tail-light mode, or leaves all three tries
unanswered, the app waits for the radar's next frame on a link that is still
up. The tone is not one of `AlertBeeper`'s cues, so the states above do not
apply to it on their own. If no cue is sounding, no pause holds and no call is
on, the notification is posted without a silent marking, so it alerts as its
channel is set to, and a short tone plays once on the notification stream.
Otherwise the notification is posted marked silent at once, and once nothing
holds it is posted again without the marking and the tone plays; a cue
starting during the tone is not waited for. It alerts once per fault per
ride. A ride is the app's own: the radar streaming again after it has been
off for at least 30 minutes, whatever the rider's **Count as parked after**
time, starts a new one, and so the next failure alerts in full again,
whether or not the last ride's entry is still in the shade. After the alert,
a repeat failure in the same ride, on the same link or after a reconnect,
only updates the entry in the shade, at once and with no tone. A tail-light
write that lands, except one of ours answered after the rider's press
(`RADAR_LINK.md`), removes the entry, and the next failure alerts again
(`RadarLinkTailLightReportTest.aRepeatFailureOnALaterConnectionOnlyUpdatesTheEntry`,
`aRepeatFailureWhileACueSoundsIsPostedAtOnceAndNeverAgain`,
`aFailureOnANewRideAlertsInFullAgain`,
`aFailureAMinuteShortOfTheNewRideGapOnlyUpdatesTheEntry`,
`theNewRideGapIsNotTheRidersParkedTime`,
`aLandedSetTakesTheFailureOffTheShade`, `aFailureAfterALandedSetAlertsAgain`).
A failure that such a write has overtaken while its alert was held never
sounds (`aSwitchThatLandsDuringTheHoldStandsTheHeldReportDown`,
`aGrantedAppsWriteThatLandsDuringTheHoldStandsTheSwitchsReportDown`).
The test pins that one form
carries the support library's silent marking and the other does not
(`ServiceNotificationsTest.theRadarLightFailureIsPostedSilentThenAlertingInPlaceAndTheDashcamsAlerts`);
no test here can check what a given phone then plays for either. If the link
ends first, the app ends it, the rider presses the light's button, or a granted
app asks for a light mode the radar refuses (for the connect-time set only;
a dusk or dawn switch's report outlasts an app's request the radar refuses:
`RadarLinkTailLightReportTest.aPressDuringTheHoldLeavesADuskSwitchsSilentPostOnly`,
`aGrantedAppsRequestDuringTheHoldStillLeavesADuskSwitchReported`), the
silent post stays and nothing sounds. A request that lands takes the entry
out of the shade, as any landed write does. When the ride service stops nothing
sounds either, since a released beeper never reads as quiet, and a stop
takes an entry already posted out of the shade
(`BikeRadarServiceWakeLockTest.theTailLightFailureDoesNotOutliveTheService`).
The wait has no length of its own: it ends when the
cue's burst, the pause or the call ends
(`RadarLinkTailLightReportTest.aFailureWithNothingInTheWayIsPostedOnceAndSoundsOnce`,
`theFailToneWaitsForACueToEnd`,
`theFailToneWaitsForAResume`, `theFailToneWaitsForAPauseToRunOut`,
`theFailToneWaitsForACallToEnd`,
`aHeldFailureIsPostedSilentlyThenAgainWithItsTone`,
`aPressDuringTheHoldLeavesTheSilentPostOnly`,
`aGrantedAppsRequestDuringTheHoldLeavesTheSilentPostOnly`,
`aHeldFailToneNeverSoundsOnceTheLinkEnds`,
`aHoldEndingAsTheRadarDisconnectsPostsNothingMore`,
`aHoldEndingAfterTheAppEndedTheLinkPostsNothingMore`,
`aHeldFailToneNeverSoundsOnceTheBeeperIsReleased`).

**The dashcam light's failure follows the same rules**, with two differences
that come from the camera. It has no stream of frames to wait for. The queue
reports a write the camera refused and one it never answered alike, so every
failure is reported only once the camera has answered a read of its battery
since, and a read left unanswered until the queue's own op timeout reports
nothing; nor does a link flagged down or ended by the app before the post. A
camera with no battery reading to answer never reports a light failure
(`CameraLightLinkControllerHarnessTest.aCameraWithNoBatteryToReadNeverProvesItAnswers`,
`unansweredWritesAreReportedOnceTheCameraAnswersARead`,
`unansweredWritesAndAnUnansweredReadReportNothing`,
`aRefusedSetWhoseFollowingReadGoesUnansweredReportsNothing`,
`aSetTheLinksEndFailedReportsNothingBeforeTheTeardownReachesIt`). And a new
ride for its alert is the camera's own link coming back after at least 30
minutes, so it holds with no radar linked
(`aFailureOnANewRideAlertsInFullAgain`,
`aFailureAMinuteShortOfTheNewRideGapOnlyUpdatesTheEntry`,
`theNewRideGapIsNotTheRidersParkedTime`). The hold, the silent post, the one alert per
fault and the landed-write rules are pinned by the camera's counterparts of
the radar's tests
(`aHeldFailureIsPostedSilentlyThenAgainWithItsTone`,
`theFailToneWaitsForAResume`, `theFailToneWaitsForAPauseToRunOut`,
`theFailToneWaitsForACallToEnd`,
`aHoldEndingAsTheCameraDisconnectsPostsNothingMore`,
`aPressDuringTheHoldLeavesTheSilentPostOnly`,
`aRepeatFailureOnALaterConnectionOnlyUpdatesTheEntry`,
`aLandedSetTakesTheFailureOffTheShade`,
`aSwitchThatLandsDuringTheHoldStandsTheHeldReportDown`), and a stop takes the
entry out of the shade
(`DashcamLightFailureServiceTest.theDashcamLightFailureDoesNotOutliveTheService`).

Audio is the primary channel, so while the service runs `AlertBeeper` must never
fail silently. (A cue that arrives after the beeper is released at service stop
is dropped; there is nothing left to play it on.) A cue that could not sound is
reported through the same hook as one that did, with a `cue_failed` marker, so
the sounded-alert tally never counts a silent cue as heard. A dead audio server (a rare but real mid-ride event) is detected by the
play failing, which triggers a throttled rebuild of the cue tracks and a retry,
so the cue still sounds once the server is back.

## Every cue is mono

Directional cues were built and shipped behind an experimental toggle, then
removed. The reasoning is recorded in `AlertBeeper.kt`'s KDoc: a cue declared as
alarm-usage audio reaches one speaker while other audio on the same phone drives
both, so a hard pan was not localisable left from right, and on a headset the
phone plays each cue on its own speaker as well, with the Bluetooth copy
arriving later.

The delayed second copy is NOT a panning defect and did not leave with panning;
it was present on every cue with the headsets tried on this phone, panned or
not. Do not read
this section as a reason to re-open panning in order to fix it. Which side a
vehicle is on is carried by the overlay, not by the audio.

## The alarm-system frame, and the non-claim

The model above has three parts: distinct alarm *classes* by timbre rather than
fine pitch, alarm parsimony, and an imminent-impact cue that cuts through the
managed beep channel and its own episode pacing when a new condition appears.
It is an informal implementation of the IEC 60601-1-8 medical-alarm pattern.
It is design inspiration only; the app is not a medical device and makes no
compliance claim.

## How this relates to the code and tests

- The **KDoc is authoritative for each cue.** `AlertBeeper.kt` describes the
  exact shape, carrier, and rationale of every tone; `AlertDecider.kt` describes
  when a beep, an all-clear, or the urgent override fires; `RadarDropDecider.kt`
  describes the drop and reconnect cues and the gate that keeps the drop cue from
  firing at a normal dismount. This document is the cross-cutting model; where it
  and the KDoc ever drift, the KDoc is correct about behaviour.
- **Decisions are pinned by tests**, so a change that quietly reverts one shows
  up as a failing, named test. A few load-bearing examples (do not rename or
  "simplify" these):
  - `cacophony scenario truck pass produces at most three audible beeps` - the
    parsimony ceiling for a single overtake with a movement signal.
  - `a lower-tier car entering further back while the closest is still close is silent` and
    `a car passing while the closest is still behind changes nothing` - the
    closest-only model.
  - `AlertDeciderPassHandoverTest` - the next car after a pass, a car that
    overtakes the closest one behind the rider, no lower count without a pass,
    and the count dropping with no movement signal.
  - `intra-tier distance flap does NOT re-fire` - the tier latch.
  - `platoon of new tids inside one episode fires once not per car` and
    `markedly faster closer bypasses episode pacing` - the urgent channel's
    episode pacing and its escape hatch.
  - `AlertBeeperCueShapeTest` pins each cue's pulse count, inter-pulse timing
    and pitch, and the alarm track each cue plays on, so the cue vocabulary
    cannot silently change.

Before changing alert behaviour, read the relevant KDoc, run the decider tests,
and replay the cue-ledger gate (`CueLedgerReplayTest`) so any change in cue
parsimony surfaces as a reviewable diff.

## Implementation notes

- `AlertBeeper` is service-scoped (allocated in `BikeRadarService.onCreate`,
  released in `onDestroy`). The first beep after every BLE reconnect lands
  on the same warm AudioTrack pool; do not allocate per-overlayJob.
  The sound demo, the volume step and the Alert sounds page build a second,
  screen-scoped beeper (`newDemoBeeper`) on the same alarm stream. It joins both halves of
  the walk-away interlock through the shared Prefs slots and never runs the
  crash repair, since the ride's beeper may hold a lift from that slot
  (`WalkAwayAlarmBeeperInterlockTest.aSoundDemoLiftIsInterlockedWithTheWalkAwayAlarmToo`,
  `DemoCuePlayerTest`). Each beeper takes the rider's level for a new lift
  from that slot (`sharedFloorBaseline`) before the stream, so a lift that
  starts while the other beeper's saved level is in the slot saves that
  level, not the raised stream (`TwoBeepersShareOneFloorTest`); do not
  collapse that seam into `loadAlarmFloor`, which would make the demo
  repair from a screen. The debug overlay's scenario beeper
  (`DebugOverlayService`) has none of this wiring; any beeper a rider
  reaches outside the debug tools needs all of it. The walk-away alarm
  captures the rider's level, forces max and sets `overrideActive` under
  `AlertBeeper.alarmStreamLock`, the lock every beeper's lift and restore
  hold, and plays its tone outside it; its restore in `stop()` and after a
  failed tone start clears `overrideActive` under the same lock. Otherwise a
  cue's lift or restore landing in between leaves the walk-away sounding
  below max, or the cue at the rider's bare level
  (`aWalkAwayStartingDuringACuesLiftStaysAtMax`,
  `aWalkAwayStartingDuringACuesRestoreStaysAtMax`,
  `aCueAsTheWalkAwayStopsIsLiftedOnceItsOverrideEnds`). The lock order is in
  the `alarmStreamLock` KDoc.
- `AlertBeeper` requests `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK` per cue with
  a re-arming abandon timer. The walk-away alarm path uses the stronger
  `_EXCLUSIVE` flavour and is separate from the close-pass path. The timer
  runs on the main thread and the cue on the playback thread, so a cue's
  focus request and floor lift, the timer's body and `release` hold one lock,
  and the timer does nothing while a cue starts or before the burst's
  last-ending cue ends. Otherwise an earlier burst's timer that comes due as a
  cue starts takes that cue's duck and lift, and a short cue played over a
  longer one ends the longer one's (`AlertBeeperEarlierTimerTest`).
