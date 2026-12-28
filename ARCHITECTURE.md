# Architecture

A map of how Bike Radar is put together, for contributors and reviewers. The
day-to-day build and test commands live in `AGENTS.md` and the CI gates in
`QUALITY_GATES.md`; this file covers the structure those commands operate on.

## The big picture

Bike Radar is a single Android **foreground service** with a **Compose-only** UI
(no fragments, no `Activity` beyond the settings/onboarding host). The service
runs for the length of a ride: it talks Bluetooth LE to the rider's rear radar
(and optionally a front camera/light and a Bosch eBike), decodes the radar's
vehicle stream, decides what the rider needs to know, and drives two outputs - a
thin on-screen overlay drawn on top of whatever app is in front, and audio cues.

Everything is designed so the parts that make safety decisions are **pure,
testable functions** with no Android or Bluetooth dependencies, exercised by the
JVM unit suite and a replay of recorded rides. The service is deliberately thin
glue around them.

```
 BLE devices state buses consumers
 ----------- ----------- ---------
 rear radar ──RadarLinkController──▶ RadarStateBus ──┐
 front cam ──CameraLightLinkController ├─▶ OverlayPipeline ─▶ RadarOverlayView (overlay)
 eBike ──EBikeStatusReader───▶ EBikeStateBus │ └▶ AlertBeeper (audio)
 batteries ──BatteryReader──────▶ BatteryStateBus ──┘
                                     ClosePassStateBus ◀── close-pass detection
                                     HaHealthBus ──▶ HaPublisher (optional MQTT)
```

## Composition: service shell + coordinators

`BikeRadarService` is the shell. It owns the coroutine `scope` and the warm
`AlertBeeper`, handles the foreground-service lifecycle, wires the parts together
and dispatches the intents sent to it. Everything else is a
**single-responsibility coordinator** injected at `onCreate`:

- `DeviceStarter` - finds the rider's devices (the event scan, the known-device
  cache, the start-up scan, pairings, the rider's picks) and starts what each is
  for: `scheduleRead` routes a sighting to the radar link, the camera link, or a
  battery read.
- `RadarLinkController` - the rear-radar BLE link: bond watch, reconnect loop,
  AMV enabling sequence (`EnablingSequence`) and decode (`RadarV2Decoder`) into
  `RadarStateBus`. It calls into `RadarTailLight`, which owns the radar
  tail-light auto-mode: the day and night modes, the mode a press holds and
  the failure report.
- `RadarLinkCoordinator` - owns the rear-radar **link state** (`RadarLinkState`)
  and the walk-away / radar-drop safety state machine that watches it. Holds the
  single state flow so multi-field transitions are atomic against readers, and
  drives the dismount alarm and the dropped-radar cue. The controller reaches
  this state through a `RadarLinkStateGateway`.
- `CameraLightLinkController` - the front camera/light BLE link (optional
  accessory): reconnect, AMV handshake for the front variant, mode-state loop,
  and time-of-day light auto-mode. It reports the camera's handshakes,
  switch-offs, each connection's end and its loop's end to
  `RadarLinkCoordinator` through a `DashcamLinkGateway`.
- `BatteryReader` - one-shot GATT battery reads for radar/dashcam into
  `BatteryStateBus`, and the instant the selected dashcam last answered one.
  `DashcamProbe` runs those reads for the dashcam on a 2 s tick, and while
  the dashcam walk-away alarm can still sound starts the next on the first
  tick at least 2 s after the camera was last heard. Home Assistant gets the
  value only when it changes, or every 5 min.
- `EBikeStatusReader` + `EBikeSnapshotCoordinator` - a **read-only** GATT client
  that subscribes to the eBike's proprietary status stream (see below) and the
  cache/derivation on top of it (odometer baseline, ride-edge, riding speed,
  lock-state changes and the drive battery level for Home Assistant).
  `EBikeReaderLifecycle` starts, stops and replaces the reader as the eBike
  data switch, the bike's pairing and Bluetooth change.
- `RideEndReporter` - what happens as a ride ends: the summary notification, the
  ride history row, the needs-attention feed, and the report of a mid-ride
  restart. The walk-away tick asks for it, and so do the radar's edges and a
  `WakeTimer` at the rider's ride end time, so a phone asleep saves the ride on
  time. All of it but the service's stop runs on a thread of its own, so no
  save holds the radar's frames or the tick's alarms, and the connection log has
  one too (`RADAR_LINK.md`, "When the radar counts as up"). A radar back
  after that time starts a new ride; a ride too small to save goes on instead
  if the radar is back within 30 minutes. The service's stop saves a ride whose
  radar is off and reports a restart still owed.
- `OverlayPipeline` - the overlay/alert loop (see below).
- `HaPublisher`, `ServiceNotifications`, `CaptureLogManager`,
  `TurnSensorController`, `RideCheckpointCoordinator`, `KnownDevices` - HA
  publishing, notification channels, the opt-in capture log, the turn sensor, the
  crash-safe ride checkpoint, and the name↔MAC cache.

## State buses

The BLE producers and the overlay/HA consumers are decoupled by process-wide
singleton `StateFlow`s rather than IBinder plumbing: `RadarStateBus`,
`BatteryStateBus`, `ClosePassStateBus`, `EBikeStateBus`, `HaHealthBus`. A
producer publishes; any number of consumers collect. This keeps the BLE code
unaware of the overlay and vice versa, and makes each side independently
testable.

## The overlay/alert pipeline

`OverlayPipeline` owns the loop that consumes `RadarStateBus` +
`BatteryStateBus` + a tick flow. The overlay and its badges update on every
emission of the three; the alert cues, close-pass detection and the ride
statistics run only on a new radar frame. It drives:

- the on-screen `RadarOverlayView` (a plain `Canvas` `View` added to a
  `TYPE_APPLICATION_OVERLAY` window) - attach/detach, per-vehicle state, and
  battery-low / dashcam-status badging;
- the `AlertBeeper` audio cues (tiered proximity beeps, the urgent
  imminent-impact cue, the all-clear chime); the radar drop/reconnect cues
  come from `RadarLinkCoordinator.evaluateRadarDrop` instead;
- close-pass detection (a state machine that emits an event, publishes it to HA
  when configured, and updates the ride tally).

## Deciders and derivers: the pure core

The actual judgement lives in small pure classes - `*Decider` / `*Deriver` - 
that take plain data and return a decision, with no Android or BLE dependency:

- `AlertDecider` - the close-pass beep tiers and the imminent-impact override.
- `BornCloseGate` - the ghost-beep filter (suppresses turn-sweep clutter born
  close, admits real closers).
- `TurnStateDecider`, `RadarDropDecider`, `WalkAwayDecider`, `RadarLeftOnDecider`,
  `ForgotToLockDecider`, `RideSummaryNotificationDecider`, the light/override
  deciders, and others.
- `RadarV2Decoder` - the vehicle-target stream decoder.

These carry the tightest test coverage in the project (a branch-coverage ratchet
on every `*Decider`/`*Deriver` plus the decoder), are replayed against a corpus
of recorded rides, and are where any behaviour change must add or update a test.

## BLE connection lifecycle

Two device classes share the AMV enabling sequence (`EnablingSequence`, with a
`DeviceVariant` selecting the rear-radar or front-camera UUID pair): the rear
radar and the front camera/light. `RadarLinkController` runs the rear link - 
bond watch → connect → handshake → subscribe to the V2 measurement stream →
decode into `RadarStateBus` - with a reconnect loop and an APK-reinstall
self-heal path (close + reopen the GATT). `BluetoothStateMonitor` tears the
links down if the adapter dies mid-ride and re-registers them when it returns.
A phone asleep in a pocket stops the clock of every coroutine `delay`, so the
service holds a wakelock while the radar connects, and a sighting of the radar
ends the wait to reconnect (`RADAR_LINK.md`, "A radar switched on while the
phone sleeps").

The eBike link is strictly read-only: `EBikeStatusReader` connects out to the
bonded eBike and subscribes to the proprietary status-notify characteristic that
Bosch Flow already streams to every subscriber - it never writes the bike's
command channel and only works while Flow holds the link.

## Optional accessories

The rider may have only a radar: the front camera/light and the eBike are
optional. Every feature that consumes their state has a graceful no-accessory
path (fall back to the radar's own speed, or skip the feature), and the
no-camera / no-eBike paths carry their own tests. A missing eBike status service produces a
"no eBike status on this bike" path, never a crash.

## Home Assistant is optional

The overlay and audio work standalone. When configured, `HaPublisher` publishes
battery, front-light mode, the eBike's lock state and drive battery, ride-edge,
ride-summary data and each finished ride, and `OverlayPipeline` close-pass
events, to the rider's own Home Assistant over MQTT, and nowhere else. See `SettingsPrivacy` for the full
disclosure of what is sent.

- **The ride history is the `ride_final` queue.** A pass reads
  `RideHistoryStore.readAll()` and sends each row not yet delivered, oldest
  first, at most the newest 20; the delivered starts and a baseline before
  which nothing is sent live in `bike_radar_learned.xml`
  (`StoredRideFinalMemory`). So an event exists only for a history row,
  whichever path wrote it, and there is no hook at the checkpoint recovery.
  A pass runs at the service's offer when it starts, at each radar connect,
  after each history write but the stop's, on new credentials, when its own
  wait for answers ends, and after a failure on the eBike sends' backoff.
  The queued closure is the pass itself, never one ride, since a slot keeps
  only the newest offer
  (`HaPublisherRideFinalTest.twoRidesWrittenWhileASendHangsBothGoOutInOrder`).
  An event goes only once its radar's event discovery has landed on the
  current credentials and Home Assistant has answered for 60 s with no
  ride-final or ride-summary publish failing, because a 2xx does not show
  the event entity heard it
  (`noEventGoesUntilHomeAssistantHasAnsweredForSixtySeconds`,
  `aRideSummaryFailureRestartsTheWait`). After 65 s of awake time with
  nothing answered, which is how a ride usually ends, Home Assistant may
  have restarted unseen, so the discovery goes again and the wait starts
  over (`aQuietGapLongerThanTheWaitRestartsIt`). Both times are counted in
  the phone's awake time, the clock a coroutine `delay` runs on, so deep
  sleep neither stretches a wait into a restart nor counts as answering.
  That `delay` leaves deep sleep out is the platform's behaviour, which no
  unit test drives.
  A radar whose rides cannot go yet holds back only its own
  (`aRadarWithNoNameDoesNotHoldBackAnotherRadarsRide`).
  The app sends each ride until Home Assistant accepts the publish, so a
  ride can arrive twice. A publish accepted while the broker is down, or
  before the entity re-subscribes after a Home Assistant restart, is lost.

- **No connection loop waits on Home Assistant.** The radar's V2 and legacy
  loops and the camera loop hand each battery reading to
  `HaPublisher.offerBattery`, the camera hands its light mode to
  `HaPublisher.offerFrontMode`, and the eBike reader's frames reach
  `HaPublisher.offerEBikeLock` and `offerEBikeBattery` through
  `EBikeSnapshotCoordinator`; all of them return at once. The send runs on the service scope, one per device and
  entity at a time, and the newest value
  goes next, except that a front-mode offer carrying no mode never replaces
  one that does (`HaPublisherTest.aDiscoveryOnlyOfferDoesNotReplaceAWaitingMode`).
  The eBike's lock state, drive battery and their retirement share one queue,
  whose send reads what is pending when it runs, so a retirement waits for a
  send in flight (`aRetirementWaitsForTheDriveBatterySendInFlightAndThenRemovesIt`).
  A failed eBike send is retried on a backoff with no new frame, and always
  sends the newest state (`HaPublisherTest.aNewerOfferDuringTheBackoffIsWhatGetsSentAndNeverTheFailedOne`,
  `aFailedDriveBatteryLevelIsRetriedOnTheBackoff`). A pending drive battery
  level is kept in memory only, so it is retried while the service runs, and a
  level held by an alerts pause keeps that backoff running and goes at its
  first retry after the pause
  (`aLevelWhoseRetryFallsInAPauseGoesAfterThePause`).
  A refused token or a URL the app will not use is not retried: new
  credentials send the lock state and a pending level again; the next start
  sends the lock state (`HaPublisherTest.aRefusedTokenIsNotRetried`,
  `newCredentialsSendADriveBatteryLevelStillPendingAtOnce`), and a
  retirement refused that way ends
  (`aRetirementRefusedForItsTokenEndsAndTimesNoRetry`), unless new
  credentials were saved meanwhile, which run it again
  (`aRetirementRefusedForAReplacedTokenStillRunsOnTheNewOne`).
  The stored state itself is deleted when eBike data is switched off,
  whether or not Home Assistant can be reached
  (`EBikeLockHeardPrefsTest.switchingEBikeDataOffDeletesItAndLeavesOnlyTheRetirementMarker`).
  A send awaited on a loop holds the radar frames behind a
  blocking request: no frame is published, so no alert is decided until the
  send returns, and the data-flow watchdog tears down a link that is streaming
  (`RadarLinkStreamingTest.aHungBatterySend*`,
  `aLinkEndsWhileABatterySendHangsDeafToCancellation`,
  `CameraLightLinkControllerHarnessTest.aHungBatterySendDoesNotHoldTheNextBatteryReading`,
  `aHungFrontModeSendDoesNotHoldTheCameraLoop`,
  `aHungFrontModeDiscoveryDoesNotHoldTheCameraLoop`,
  `aLinkEndsWhileAFrontModeSendHangsDeafToCancellation`,
  `EBikeStatusReaderLoopTest.aHungLockSendDoesNotHoldTheEBikeFrames`,
  `aHungDriveBatterySendDoesNotHoldTheEBikeFrames`).

## Accessibility scope

Bike Radar is a riding aid built around sight and sound: audio cues are the
primary channel (they work with the phone in a pocket or mounted in sunlight),
and the overlay is deliberately non-interactive - its window passes every touch
through so the app underneath stays usable, which also means screen readers
cannot land on it. Screen-reader support for the in-ride overlay is therefore
out of scope by design; the in-app screens (settings, onboarding) follow
platform conventions, keep icon-only controls labelled, and aim for WCAG AA
text contrast.

## The riding-aid notice

- **The riding-aid notice is in front of EVERY other destination, and that
  ordering is the feature.** `startDestination` (`ui/SafetyNoticeGate.kt`)
  answers "safety-notice" whenever `Prefs.safetyNoticeAcknowledged` is false,
  before it looks at `firstRunComplete` at all. That is what lets ONE flag,
  defaulting false, serve a fresh install and an install upgrading from a
  version that never wrote the key, without either seeing the screen twice.
  Making it an onboarding step instead would skip every existing rider
  silently, since they are already past onboarding, and no manual test on a
  set-up phone would show it. `SafetyNoticeGateTest` pins all four
  combinations plus the fact that `MainActivity` routes through the gate
  rather than re-deriving the branch; `SafetyNoticeAcknowledgeTest` drives the
  real button in the real activity as an upgrading rider.
  It gates ACTIVITIES, never the service: the overlay and the foreground
  notification still reach an unacknowledged rider, which is what
  `BootReceiver` produces on `MY_PACKAGE_REPLACED` and what
  `MainActivitySmokeTest.theServiceStillStartsWhileTheNoticeIsUp` pins.
  `RadarConsentActivity` is the second reader of the flag and the one that
  matters most, being exported: it shows the notice in front of its question,
  and only after the decider's refusals, so a ride in progress or an unknown
  caller is still answered with no screen at all. The consent screen ignores
  touches for the double-tap timeout each time it comes to the front,
  because the second tap of the double tap that opened it from the other app
  can land there
  (`NoScreenBeforeTheNoticeTest.aTouchOnTheNoticeAsItComesToTheFrontIsIgnoredAndOneAMomentLaterLands`).
  The question replaces the notice in place, so it does the same after "I
  understand" (`NoScreenBeforeTheNoticeTest.aDoubleTapOnTheNoticeAnswersNothing`).
  In `NoScreenBeforeTheNoticeTest` the tests with a caller the decider accepts
  are the ones where that gate does work; the two refusal tests use a caller or
  a moment the decider rejects on its own, so they cannot see it.

## Capture log files

By default a file opens per radar connection after the handshake, so a
mid-ride radar drop splits one ride across files with the gap between them
unrecorded, and an ordinary capture carries neither the DIS serial nor the
device-ID frame. The stream's frames from its subscribe until the header's
firmware and settings lines are written are held in memory and written
after the header, so the first 3204 line is the radar's first frame
(`CaptureLogManager.holdRadarFrames`, `releaseHeldFrames`). Only those
frames are held, and none with logging off. With a file already open (the
setup transcript below), frames go in as they arrive, ahead of the
firmware line. A radar that never completes the handshake produces no
capture, unless it takes the legacy-stream fallback, which opens one after
the abort. **Record connection setup** (`Prefs.setupTranscriptEnabled`)
opens the file before the GATT connect and keeps one file across the whole
reconnect loop, successful rides included. It is the tool for
unsupported-hardware reports, and carries the serial and device-ID frame
when the handshake gets that far; its subtitle and the issue template tell
reporters to turn it off when done. The open file is listed on the Debug
screen marked as recording: its row withholds delete, and Delete all and
prune skip it (`deletableCaptureLogs`, `CaptureLogManager.prune`), because
unlinking it under the live writer loses the session silently. Turning the
transcript toggle off closes the file at the end of the next attempt that
gets a GATT connection (a whole ride, if that attempt is one), or when the
service stops or Bluetooth drops. Turning the capture-log master switch off
closes it at the next attempt (`CaptureLogManager.open`).
Separately, each link stores its discovered-service table and abort token
(`Prefs.radarLinkProbe`, `Prefs.cameraLinkProbe`; one slot per link,
deliberately), printed in the diagnostic bundle and, kept only in its
expected shape, in the problem report. The exits before service
discovery record an outcome with no table, so a bundle never reports the
previous attempt's stopping point as this one's. Within a process each
distinct answer keeps its first-seen `since=` stamp (`LinkProbeRecorder`);
the slot holds one line, so after a restart only the stored answer keeps
its age and any other answer restamps.
Every file's header carries a build stamp, with `commit=` on non-release
builds only, and a `# clock unix_ms=.. mono_ms=..` anchor that lets packet
stamps be converted to the elapsedRealtime sensor series by subtraction
(the NTP caveat is in the `CaptureLogManager` KDoc). **A release-variant
capture is NOT attributable to a tree**: two release APKs built from
different code stamp identically. Why, and the `commit=unknown` fallback:
`BuildStamp` KDoc.

## Location for light auto-mode

Both light auto-modes read the rider's location at each connect to time
sunrise and sunset, falling back to London when there is none.

**Android grants the while-in-use `ACCESS_COARSE_LOCATION` only while a
screen of the app is visible, never to the `connectedDevice` service**
(observed on a Pixel, Android 16: appop `Reject [fgsvc]`), and a refused
read returns null like "no fix", so the handshake reads alone would leave
most rides on London. `MainActivity`'s resume hook and the settings
listener in `BikeRadarApp` read it too, and
`LocationCache` keeps one area rounded to tenths of a degree under
`getNoBackupFilesDir()`, deleted whenever it stops being used: grant gone
(seen at the next process start), neither auto-mode in use (the front one
counts only with a front camera selected), or manual coordinates set. A
distance-only radar's tail light still counts as in use, though the Light
auto-mode page does not ask for location on its behalf: a rider who changes
radar needs the area, and turning that switch off removes it, unless the front
light still uses it.
Robolectric cannot model the refusal; `LocationCacheRefreshTest` and
`MainActivitySmokeTest.aScreenResumedAfterAFixArrivesSavesTheArea` pin the
rest.

## Where to look

The table below maps each responsibility above to its file. The BLE wire
protocol is documented in the sibling `bike-radar-docs` repository.

## Key files

| Path | Role |
|------|------|
| `app/src/main/java/es/jjrh/bikeradar/BikeRadarService.kt` | Foreground-service shell + intent dispatch; coordinators injected at onCreate |
| `app/src/main/java/es/jjrh/bikeradar/DeviceStarter.kt` | Event and start-up scans, known-device cache replay, pairings and the rider's picks; routes each device to the radar link, the camera link, the eBike reader or a battery read (`scheduleRead`, which owns the battery-read throttle) |
| `app/src/main/java/es/jjrh/bikeradar/RadarLinkCoordinator.kt` | Owns `_radarLinkState` + the walk-away/radar-drop transitions (markLinkOpen/markConnected/markDisconnected/tick/evaluate*); the `RadarLinkStateGateway` and `DashcamLinkGateway` impl |
| `app/src/main/java/es/jjrh/bikeradar/RadarLinkController.kt` | Rear-radar BLE link: bond watch, reconnect loop, AMV handshake, decode->RadarStateBus (reaches the link state via `RadarLinkStateGateway`) |
| `app/src/main/java/es/jjrh/bikeradar/RadarTailLight.kt` | Radar tail-light auto-mode: the connect-time set, the dusk/dawn switch, the mode a press holds, what a granted app's write changes and the failure report; `RadarLinkController` calls into it, one `Link` per completed handshake |
| `app/src/main/java/es/jjrh/bikeradar/CameraLightLinkController.kt` | Front camera/light BLE link: reconnect loop, AMV (FRONT_CAMERA) handshake, mode-state loop, time-of-day light auto-mode (optional accessory; reads the radar off-time via an injected lambda, reports handshakes, switch-offs and link ends via `DashcamLinkGateway`) |
| `app/src/main/java/es/jjrh/bikeradar/BatteryReader.kt` | One-shot GATT battery reads (0x2A19) for radar/dashcam -> BatteryStateBus + HA; the in-flight guard. `DeviceStarter.scheduleRead` owns the throttle and calls it |
| `app/src/main/java/es/jjrh/bikeradar/BleConnect.kt` | What the radar, camera and eBike links and the battery read share: the LE connect, the close-once client teardown, and `ServiceDiscovery`, the bound on an unanswered discovery request |
| `app/src/main/java/es/jjrh/bikeradar/BleOpQueue.kt` | Single-inflight GATT op queue each link's connection runs its reads, writes and subscribes through; a call that throws fails its own op and the queue goes on |
| `app/src/main/java/es/jjrh/bikeradar/DashcamProbe.kt` | The dashcam liveness probe's tick and its pure launch decision, including the walk-away alarm's armed cadence |
| `app/src/main/java/es/jjrh/bikeradar/CaptureLogManager.kt` | Per-ride capture-log lifecycle (open/close/gzip/prune); opt-in |
| `app/src/main/java/es/jjrh/bikeradar/LinkProbe.kt` | Pure formatter and parser for the stored connection probe (discovered GATT table + abort token) the diagnostic bundle and the problem report print |
| `app/src/main/java/es/jjrh/bikeradar/BuildStamp.kt` | Pure formatter for the build-provenance line in the capture header, the crash report, the diagnostic bundle and the problem report, plus the BuildConfig binding; release builds carry no commit |
| `app/src/main/java/es/jjrh/bikeradar/PublicReport.kt` | Pure builder of the problem report a rider posts on a public issue: each field kept only in its expected shape, times as offsets and day ages, and `Input` pinned field by field (`PublicReportInputTest`) so a new field is a decision |
| `app/src/main/java/es/jjrh/bikeradar/LinkEventJournal.kt` | The always-on connection log: a line is queued by whoever logs it and written by the log's own thread. Read by the Debug screen, the diagnostic bundle and the problem report |
| `app/src/main/java/es/jjrh/bikeradar/ReportJournal.kt` | Default-deny reshaper of connection-log lines for that report: a line prints only if it matches a template, name slots become `[radar]`, `[camera]` or `[device]`, any other line is only counted. The templates are exactly the writers' literals (`JournalScopeIsDisclosedTest.theReportTemplatesAreExactlyTheLinesTheWritersWrite`) |
| `app/src/main/java/es/jjrh/bikeradar/CrashSummary.kt` | The newest crash cut to its class chain and code locations, for that report. Messages are dropped; a message line survives only shaped as a code location, or as a cause or suppressed header with a class name straight after a frame or a `... N more` line (`CrashSummaryTest`) |
| `app/src/main/java/es/jjrh/bikeradar/ui/ReportProblem.kt` | Settings -> About -> Report a problem: shows the whole report and copies it on request |
| `app/src/main/java/es/jjrh/bikeradar/ui/ReportGatherer.kt` | What that report reads from the phone, as counts, flags and raw lines for `PublicReport` |
| `app/src/main/java/es/jjrh/bikeradar/RideEndReporter.kt` | What the app does as a ride ends: posts the summary, appends the history row, saves the needs-attention feed, resets the ride's statistics on a new ride, first saving a ride still waiting, saves a ride whose radar is off as the service stops, and reports a mid-ride restart with its recorded cause, on the summary, in a notice or as the service stops |
| `app/src/main/java/es/jjrh/bikeradar/RideSummaryNotificationDecider.kt` | Pure decider for the post-ride summary notification: whether a ride is worth one, and the gap that starts a new ride. `RideSummaryEdgeTracker` applies it (ride end = the radar off for the rider's time; a new ride on a reconnect after that time with a ride waiting, after the summary posted, or after a long gap; a restart notice can take the summary's slot) |
| `app/src/main/java/es/jjrh/bikeradar/CrashLogger.kt` | Process-wide uncaught-exception recorder (reports to `crashes/`, capture-log emergency flush hook); surfaced on the Debug screen with the unclean-restart counter |
| `app/src/main/java/es/jjrh/bikeradar/BluetoothStateMonitor.kt` | Adapter on/off watch: tears the links down when Bluetooth dies mid-ride, re-registers the scan + kickstarts them when it returns |
| `app/src/main/java/es/jjrh/bikeradar/WakeTimer.kt` | Runs a block at a set time by a delay and by an alarm that wakes a sleeping phone; ends an alerts pause, brings the walk-away alarm's reminder and the forgot-to-lock one, saves a finished ride, and switches the front camera's light at sunset and sunrise. The alarm is exact from Android 14, and on 12 and 13 while the app holds the exact-alarm permission; without it a sleeping phone can wake up to 10 minutes late. Deep Doze can hold it longer on any version |
| `app/src/main/java/es/jjrh/bikeradar/RideWakeLock.kt` | A partial wakelock with a hard cap. The service has five kinds: a ride's radar drop, the radar-left-on check, the dashcam walk-away alarm, an alarm's save of the ride and the setting of that alarm, and the radar connecting |
| `app/src/main/java/es/jjrh/bikeradar/RadarConnectHold.kt` | Rations the last of those to 4 minutes in any hour, so this lock keeps the phone awake no longer than that for a radar that is on and fails every attempt |
| `app/src/main/java/es/jjrh/bikeradar/RideCheckpoint.kt` | Crash-safe ride checkpoint in one file (pure write-gate decider + store); flushed into ride history at the next start after a process death, as a new ride begins over one never saved, or as the service stops with the radar off. A ride the history cannot take stays in it, and every later pass and start tries again. A slot a start cannot read is tried again at every pass; a ride a crash cut short that is read then gets no restart notice |
| `app/src/main/java/es/jjrh/bikeradar/RideHistoryStore.kt` | Local ride history for the Ride history screen: one JSON line per finished ride, its urgent warnings and radar drops included, capped; with Home Assistant set up, the queue of `ride_final` events, which leave the urgent warnings and radar drops out |
| `app/src/main/java/es/jjrh/bikeradar/TurnSensorController.kt` | Gyroscope yaw-rate feed for `TurnStateDecider` (gravity-projected, mount-orientation independent); drives the turn-aware alert hold and writes the `# turn yaw` capture trace |
| `app/src/main/java/es/jjrh/bikeradar/HaPublisher.kt` | HA MQTT publishing (battery, front-light mode, eBike lock state and drive battery, ride-edge, ride-summary, each finished ride); rebuilds HaClient per call, except for the front-light mode |
| `app/src/main/java/es/jjrh/bikeradar/ServiceNotifications.kt` | Notification channels + the persistent foreground notification |
| `app/src/main/java/es/jjrh/bikeradar/KnownDevices.kt` | name<->MAC SharedPreferences cache, shared by the HA + battery paths; also names a radar that is not the pick, started with no sighting |
| `app/src/main/java/es/jjrh/bikeradar/HaStatusDeriver.kt` | Pure four-state Home Assistant status; every HA surface reads it rather than re-deriving one |
| `app/src/main/java/es/jjrh/bikeradar/RadarLinkStatus.kt` | Pure "is the app working the radar link right now", fed by the service-published link state; one input to `deviceLinkState` rather than a status of its own |
| `app/src/main/java/es/jjrh/bikeradar/ui/SafetyNoticeGate.kt` | Pure `startDestination` - where a rider belongs on launch. The notice outranks both other destinations; see "The riding-aid notice" above on why that ordering is the feature |
| `app/src/main/java/es/jjrh/bikeradar/ui/SafetyNotice.kt` | The riding-aid notice. ONE composable with three routes: the launch gate, the consent screen another app opens, and Settings -> About, where the same button closes the screen instead of storing the flag. Do not add a variant for any of them |
| `app/src/main/java/es/jjrh/bikeradar/ui/SettledTaps.kt` | The navigation graph's fade length and its touch guard, which drops a gesture that starts before the screen on show has settled, or within the double-tap timeout of its window gaining focus. Also `SettledAlertDialog`, the one dialog every screen uses: it drops touches for the double-tap timeout after it shows |
| `app/src/main/java/es/jjrh/bikeradar/ui/SystemRowVisibility.kt` | Pure `deviceLinkState` classifier - the ONE answer to "is this device delivering", read by the home card, both Settings surfaces and each device screen |
| `app/src/main/java/es/jjrh/bikeradar/ui/DeviceStatusLabels.kt` | The ONE word per state per device, in every language the app ships. Gender is why radar / camera / eBike each get their own mapping; English collapses all three, so nothing in the en strings shows a mismatch |
| `app/src/main/java/es/jjrh/bikeradar/PermissionsSummaryDeriver.kt` | Pure permissions-row summary (all-granted / partial / action-needed) |
| `app/src/main/java/es/jjrh/bikeradar/BatteryChipLevel.kt` | Pure battery derivations: `batteryIsLow` (shared by the chip and the overlay marker), the chip's colour band, `lowBatterySlugs`, and `overlayBatterySlugs` (which low devices the overlay marks: the picked camera and the radar) |
| `app/src/main/java/es/jjrh/bikeradar/RadarV2Decoder.kt` | V2 target-struct decoder (stateful) |
| `app/src/main/java/es/jjrh/bikeradar/EnablingSequence.kt` | AMV 04 handshake; `DeviceVariant` selects rear-radar or front-camera UUID pair |
| `app/src/main/java/es/jjrh/bikeradar/RadarOverlayView.kt` | Canvas overlay |
| `app/src/main/java/es/jjrh/bikeradar/AlertCue.kt` | Pure mapping from an `AlertDecider` event to the cue it sounds; the ride, the debug overlay and the sound demo all go through it |
| `app/src/main/java/es/jjrh/bikeradar/CuePlayer.kt` | The play-a-cue interface `AlertBeeper` implements, and `playCue`, the one place an `AlertCue` becomes a sound |
| `app/src/main/java/es/jjrh/bikeradar/SoundDemo.kt` | The example ride's scripted scene, run through a fresh `AlertDecider` at the rider's alert distance from Settings and at the default one in onboarding, with every other setting at its default, so it cannot teach a sound the ride would not make |
| `app/src/main/java/es/jjrh/bikeradar/ui/SoundDemoStep.kt` | The example ride screen (onboarding and Settings), its screen-scoped beeper, and the volume-key routing both sound screens share |
| `app/src/main/java/es/jjrh/bikeradar/ui/AlertVolumeStep.kt` | The alert volume screen (onboarding and Settings) and the one Alert volume slider |
| `app/src/main/java/es/jjrh/bikeradar/ui/SettingsAlertSounds.kt` | Settings -> Alerts -> Alert sounds: each cue with its meaning, playable while the radar is off |
| `app/src/main/java/es/jjrh/bikeradar/ui/SettingsOverlay.kt` | Settings -> Overlay: how the overlay strip looks, the drop warning's stay on screen and the battery warnings. It keeps clear of a ride's strip and of the dead-radar banner (`ReconnectBanner.up`), which are drawn over it |
| `app/src/main/java/es/jjrh/bikeradar/ui/OverlayDemo.kt` | That page's live demo: the app's own strip inside the page, its switch and its clock. `ui/OverlayDemoTraffic.kt` is its traffic, a pure function of time that never goes to `RadarStateBus` |
| `app/src/main/java/es/jjrh/bikeradar/OverlayLook.kt` | The settings that decide how the strip is drawn, and the one function handing them to a `RadarOverlayView`, for the ride, the debug overlay and the demo. The drift against burn-in (`StripDrift`) is the ride's and the banner's alone |
| `app/src/main/java/es/jjrh/bikeradar/ui/SettingsClosePass.kt` | Settings -> Close passes: the counting switch and what counts |
| `app/src/main/java/es/jjrh/bikeradar/ui/SettingsAdvanced.kt` | Settings -> Advanced: what ends a ride and the parked timings |
| `app/src/main/java/es/jjrh/bikeradar/ui/StatusClock.kt` | The one 5 s clock every status screen ticks from; reads on resume before its first wait |
| `app/src/main/aidl/es/jjrh/bikeradar/ipc/IRadarService.aidl` | The cross-app interface itself, and the only file a consumer compiles against; its KDoc is the consumer-facing documentation |
| `app/src/main/java/es/jjrh/bikeradar/ipc/RadarContract.kt` | Cross-app wire contract: version, capability bits, size codes, light-mode values, bind strings, and the consent screen's action, extras and result codes. Permissive, and references nothing in the app |
| `app/src/main/java/es/jjrh/bikeradar/ipc/RadarStateProjection.kt` | The projection from `RadarState`/`Vehicle` onto that wire; the half a consumer cannot use, which is why it is not in the contract |
| `app/src/main/java/es/jjrh/bikeradar/ipc/RadarStateParcel.kt` | The only `Parcelable` on that contract; version leads, targets marshalled inline |
| `app/src/main/java/es/jjrh/bikeradar/ipc/RadarVehicleParcel.kt` | One target as carried over the contract; a plain data class, not a `Parcelable` |
| `app/src/main/java/es/jjrh/bikeradar/access/RadarAccess.kt` | Who may read the stream and who may act on the hardware. The consent screen's WIRE is not here; it is `RadarContract.Consent`, so a consumer can copy it |
| `app/src/main/java/es/jjrh/bikeradar/ipc/RadarIpcService.kt` | The exported bound service. A shell: binder lifetime, the frame feed, and re-checking grants when the store changes |
| `app/src/main/java/es/jjrh/bikeradar/ipc/RadarIpcBinder.kt` | The contract implemented, and where every grant check lives. Listener registry, one live registration per package, revocation |
| `app/src/main/java/es/jjrh/bikeradar/ipc/RadarOverlayGate.kt` | Which apps are asking for our overlay to be hidden. Held per package so a crashed consumer cannot leave the rider without it |
| `app/src/main/java/es/jjrh/bikeradar/ipc/RadarControlBridge.kt` | How the service reaches the live radar link for a tail-light write; install on connect, reset on teardown |
| `app/src/main/java/es/jjrh/bikeradar/CameraLightController.kt` | Front camera/light mode-set writes and notify parser |
| `app/src/main/java/es/jjrh/bikeradar/LocationCache.kt` | The rider's approximate area for SunsetCalculator: read while a screen is visible, kept in one rounded slot outside backups, deleted when it stops being used |
| `app/src/main/java/es/jjrh/bikeradar/RideLocationResolver.kt` | Pure location resolver for the light auto-modes (manual coordinates -> approximate area -> London) + the coordinate input sanitize/parse/validate/format helpers |
| `app/src/main/java/es/jjrh/bikeradar/ScanGate.kt` | Pure accept/reject gate for an active BLE scan result (name-match AND bonded), used by `DeviceStarter`'s start-up scan |
| `app/src/main/java/es/jjrh/bikeradar/EBikeStatusReader.kt` | Read-only GATT client subscribing to Bosch Flow's proprietary status stream |
| `app/src/main/java/es/jjrh/bikeradar/EBikeReaderLifecycle.kt` | Starts, stops and replaces that reader, following the eBike data switch, the bike's pairing and the adapter; what is forgotten when it stops |
| `app/src/main/java/es/jjrh/bikeradar/EBikeSnapshotCoordinator.kt` | Owns the eBike snapshot cache + derived state (odometer baseline, ride-edge detection, riding speed, lock-state changes and drive battery level for HA); fed by the status reader's callback |
| `app/src/main/java/es/jjrh/bikeradar/EBikeStatusDecoder.kt` | TLV decoder for the proprietary status stream (add new object IDs here) |
| `app/src/test/java/es/jjrh/bikeradar/RadarV2DecoderTest.kt` | JVM unit tests |
