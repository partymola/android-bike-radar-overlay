# Radar link

What the rear radar's link must not do, and the test that pins each. Read it
before changing `RadarLinkController`, `RadarTailLight`,
`RadarLinkCoordinator`, `RadarSelection` or `DeviceStarter`.
[`AGENTS.md`](AGENTS.md) has the build and test commands.

## Choosing the radar

- Radar selection is name-match by default; a rider with more than one radar
  bonded can pin this bike's (`Prefs.radarMac`), and a pinned-and-still-bonded
  MAC overrides the name-match in `DeviceStarter.scheduleRead` so a sighting
  links only the pinned radar, not another rear unit. So does a pin when the
  paired list reads empty, which Bluetooth off and a refused read both produce
  (`RadarSelection.pinHolds`,
  `RadarSelectionTest."an empty bonded read with a pin links no other radar"`).
  Pure decider in
  `RadarSelection.shouldLinkRadar`; managed in Settings -> Connections -> Radar,
  and in setup's pairing step until the radar's name can only be a rear unit
  (`setupOffersPick`). A pin changed while a link to another radar runs moves
  that link, and a pinned radar paired later moves it when it is paired or
  sighted;
  the old loop is joined before the pinned radar starts
  (`RadarLinkController.followPin`,
  `BikeRadarServiceRadarPinTest.aPin*`,
  `RadarLinkChoosingRadarTest.aPinMovedWhileStreamingEndsTheOldLinkBeforeThePinnedOneOpens`).
  The move is refused unless its pin is still the stored one, since a
  sighting can read a pin that the rider changes before the move runs
  (`aFollowOfAPinTheRiderHasSinceChangedLeavesTheLinkAlone`,
  `BikeRadarServiceRadarPinTest.aSightingsFollowHeldWhileThePinChangesLeavesTheLinkOnTheNewPin`).
  With no link running and alerts not paused, the service also starts this
  bike's radar with no sighting, since the scan reports a radar already on
  only once: the paired pin, else the only paired radar, and none of several
  (`DeviceStarter.startRadarIfIdle`,
  `BikeRadarServiceRadarPinTest.aPinSetWhileNoLinkRunsStartsALinkToIt`). It does
  so when the service starts, whether or not the known-device cache holds the
  radar
  (`BikeRadarServiceCachedRadarTest.aServiceStartedWithAPairedRadarTheCacheLacksStartsIt`),
  when the pin changes, when a pause ends
  (`BikeRadarServiceRadarPauseTest.aRadarSightedWhilePausedLinksWhenThePauseEnds`),
  when the linked radar is unpaired
  (`BikeRadarServiceRadarPairingTest.aReplacementPairedBesideTheOldRadarLinksWhenTheOldOneIsUnpaired`)
  and when Bluetooth comes on, which first ends any loop still running, such as
  one started while it was off
  (`BikeRadarServiceCachedRadarTest.aLoopStartedWithBluetoothOffStartsAfreshWhenItComesOn`).
  Debug's Force radar reconnect ends the loop and starts it the same way, so
  with several radars paired and none pinned it leaves the radar waiting for a
  sighting, and during a pause it waits for the pause to end
  (`RadarConnectServiceTest.aForcedReconnectStartsTheRadarAgainInOneLoop`,
  `aForcedReconnectDuringAPauseStartsNothingUntilItEnds`). The new loop opens
  only once the old one has torn down
  (`RadarLinkChoosingRadarTest.aStartDuringTheTeardownWaitsForIt`).
  Starting a radar that is not the pin this way is a guess, until that radar is
  sighted, paired, pinned or replayed from the cache
  (`RadarLinkChoosingRadarTest.aGuessGivesWayUntilItsRadarIsNamed`). A guess
  goes by the radar name the known-device cache holds, if any, as the cache
  replay does, since the link's name decides the radar's Home Assistant device
  (`BikeRadarServiceCachedRadarTest.aRadarPairedUnderAnotherNameKeepsTheCachedOne`,
  `aCachedNameThatIsNotARadarsDoesNotNameTheLink`).
  **A guess takes an empty slot only, gives it to any other radar selected as
  above when that one is paired, and gives it to one sighted while alerts are
  not paused, unless the guess has already streamed**
  (`aGuessOnAStalePairedListLeavesARunningLoopAlone`,
  `aGuessThatStreamedGivesWayToAPairing`,
  `aGuessThatNeverStreamedGivesWayToASighting`,
  `aGuessThatStreamedKeepsItsLinkFromASightingAfterADropToo`). Any other loop
  keeps its slot from a paired radar that is not the pin
  (`BikeRadarServiceRadarPairingTest.aPairedLinkNeverGivesWayToAnotherPairedRadar`,
  `aCachedRadarStillWaitedForKeepsItsLinkWhenASpareIsPaired`). A pause stops
  no loop, so while one runs a radar's pairing counts at once, paused or not
  (`BikeRadarServiceRadarPauseTest.aRadarPairedAgainDuringAPauseTakesTheLinkFromASpareThatStreamed`,
  `aPinPairedAgainDuringAPauseTakesTheLinkAtOnce`). With none running, a
  radar's pairing starts nothing until the pause ends. Then the radar paired
  last starts as if paired at that moment, so a spare paired beside it does not
  hold it back (`aRadarPairedWhilePausedLinksWhenThePauseEnds`,
  `aRadarUnpairedAndPairedAgainDuringAPauseLinksWhenItEnds`,
  `ofTwoRadarsPairedDuringAPauseTheLastLinksWhenItEnds`). A paired pin goes
  first (`aPinGoesBeforeARadarPairedDuringAPause`), a radar unpaired again
  does not start (`aRadarPairedDuringAPauseAndUnpairedAgainIsNotStarted`), and
  a loop started during the pause keeps its slot
  (`aRadarPairedDuringAPauseLeavesALoopStartedSinceAlone`). The pairing is
  kept in memory only, until that start is tried with a readable paired list
  (`aRadarPairedDuringAPauseThatEndsWithBluetoothOffLinksWhenItComesOn`) or
  the service stops.
  The notice asking to pair the radar again goes when a radar is paired, on a
  completed handshake and on a legacy stream's first frame. A sighting, a pin
  or a start leaves it up
  (`BikeRadarServiceRadarPairingTest.theRePairNoticeOutlivesTheCacheReplaysStart`,
  `RadarLinkChoosingRadarTest.theRePairNoticeOutlivesASighting`,
  `theRePairNoticeOutlivesAGuess`,
  `theRePairNoticeGoesOnceALegacyRadarStreams`).
  A failed bonded read never moves a running link
  (`RadarSelectionTest."an empty bonded read never moves a running link"`), so
  on one the other radar keeps streaming until the pinned one is next sighted.
  In AOSP, `getBondedDevices` returns an empty set unless the adapter is on,
  and a device joins the paired list before its pairing broadcast is sent, so
  a non-empty list is taken as complete. A radar starts only if that list
  holds it or the list is empty (`RadarSelection.mayStartLink`,
  `BikeRadarServiceRadarPinTest.aPinnedRiderStartsNoAddressTheReadablePairedListLacks`).
  `DeviceStarter.kickstartFromCache` removes from the known-device cache every
  entry a non-empty list lacks, so a replay never starts it. A running link to
  an address the list lacks gives way to a radar the list holds, since no
  bond-removed broadcast comes for an address already unpaired to end that
  loop (`RadarSelection.shouldReplaceUnpairedLink`,
  `BikeRadarServiceCachedRadarTest.aStaleCachedAddressDoesNotHoldTheLinkSlot`,
  `RadarLinkChoosingRadarTest.aStartForAPairedRadarEndsALinkToAnUnpairedOne`).

## The older-radar stream

- Never subscribe the CCCD of `6a4e3203` (V1 radar char) on a radar that has
  `6a4e3204`. Writing that CCCD before the enabling sequence (fw 6.70) drops
  the radar into V1: the handshake succeeds, V1 heartbeats arrive on
  `6a4e3203`, and `6a4e3204` never emits. Later connections that never touch
  the CCCD get no V2 either, until the radar is power-cycled (the V1 lock).
  See `Uuids.RADAR_V1`.
  - **The one sanctioned subscribe is the legacy-stream fallback**, and its
    gate is that whole exception. `RadarLinkController.legacyStreamChar`
    returns the characteristic ONLY when the radar service carries no
    `6a4e3204`, read off the discovered GATT table rather than the stored
    probe. A radar with V2 therefore cannot reach the subscribe, so the V1
    lock cannot be applied to a radar it would cost anything.
    `RadarLinkLegacyStreamTest` pins both directions: falls back when
    the characteristic is absent, never falls back when it is present
    however the handshake ends.
  - **Do not relax that gate to a retry count.** A count fires on a healthy
    radar after a transient handshake failure, which is precisely when the V1
    lock is expensive - it would cost the rider V2 until they power-cycle. The
    absence of `6a4e3204` is a fact about the hardware; a retry count is a
    guess about the moment.
  - The stream itself carries range only. `RadarV1Decoder` writes a zero
    closing speed and sets `lateralUnknown` on every track, and both are
    fail-closed sentinels rather than measurements: the urgent cue and
    close-pass detection must stay shut on it, while the distance-scored
    awareness tiers and the all-clear still work. `RadarV1SafetyTest` is the
    argument, and it holds close-pass shut even if a rider speed later arrives
    from another source. Read it before widening this path.

## Service discovery

- **A discovery request left unanswered ends the attempt once 60 s of the
  phone's awake time have passed since it went out.** The bound starts when
  `STATE_CONNECTED` asks for discovery, and again at the re-discovery after a
  cache refresh. The wait for the connection itself has none, since the link
  opens with autoConnect. A request that `discoverServices()` refuses or
  throws on ends the attempt at once. Either way the attempt backs off like
  any failed one
  (`RadarLinkFakeRadarTest.aDiscoveryThatNeverAnswersEndsTheAttemptAMinuteAfterTheConnect`,
  `RadarLinkDiscoveryHandshakeTest.theDiscoveryAfterACacheRefreshGetsABoundOfItsOwn`,
  `aDiscoveryRequestTheStackRefusesEndsTheAttemptAtOnce`,
  `aDiscoveryRequestThatThrowsEndsTheAttemptAtOnce`,
  `aLinkWaitingForItsConnectionHasNoDiscoveryBound`,
  `ServiceDiscoveryTest.aRequestThatThrowsFailsAtOnce`). The unanswered
  request is journalled once per reconnect episode, and a restarted loop
  starts a new one
  (`RadarLinkFakeRadarTest.twoUnansweredDiscoveriesInARowJournalOneLineAndALinkStartsANewEpisode`,
  `aRestartedLinkJournalsItsFirstUnansweredDiscoveryAgain`).
  The front camera and the eBike reader share the bound (`ServiceDiscovery`
  in `BleConnect.kt`;
  `CameraLightLinkControllerHarnessTest.aDiscoveryThatNeverAnswersEndsTheAttemptAMinuteAfterTheConnect`,
  `EBikeStatusReaderLoopTest.aDiscoveryThatNeverAnswersEndsTheAttemptAMinuteAfterTheConnect`).

## A radar switched on while the phone sleeps

- **The phone is held awake from `STATE_CONNECTED` to the radar's first data
  frame, or to the attempt's end, whatever ends it, and through the 1.5 s
  before a quick reconnect.** The setup sequence is full of short `delay`s,
  whose clock stops when the phone sleeps, and the radar streams only near its
  end
  (`RadarLinkAwakeTest.thePhoneIsKeptAwakeFromTheConnectionToTheFirstFrame`,
  `aConnectionReportedBeforeTheOpenerReturnsKeepsThePhoneAwake`,
  `aConnectionReportedAgainWhileTheRadarStreamsTakesNothing`,
  `aLegacyRadarsFirstFrameLetsThePhoneSleep`,
  `aHandshakeThatFailsKeepsThePhoneAwakeUntilTheQuickReconnect`,
  `aForcedReconnectBeforeTheQuickReconnectLetsThePhoneSleep`,
  `aDiscoveryNeverAnsweredIsWaitedOutAwakeAndThenLetsThePhoneSleep`,
  `aForcedReconnectWhileConnectingLetsThePhoneSleep`,
  `aPinMovedWhileConnectingLetsGoOfTheOldRadarsLock`,
  `RadarConnectServiceTest.aRadarConnectingHoldsItsOwnWakeLockUntilTheServiceStops`,
  `aConnectionThatFailsReleasesTheWakeLockWithTheServiceRunning`,
  `aRadarConnectingAfterTheServiceStopsTakesNoWakeLock`).
  The wait for the connection itself has no hold: Bluetooth is left to wake
  the phone when it comes, which no test here can show.
- **The hold is rationed to 4 minutes in any hour, all attempts together.** A
  radar that is on and fails every handshake reconnects 1.5 s later each time,
  and would otherwise keep the phone awake until its battery ran out. Once the
  ration is spent the link goes on trying without it, and the journal says
  `radar connect hold spent; the phone can sleep while the radar connects`,
  once until an hour has passed with no hold. The 4 minutes cover the slowest
  single connection that can still stream, by the code's own limits;
  `RadarConnectHold.RATION_MS` lists what is not counted. Raise them if a
  step's limit grows
  (`RadarConnectHoldTest.noHourHoldsMoreThanFourMinutesHoweverOftenTheRadarFails`,
  `spentLateInOneHourItIsNotWholeAtTheStartOfTheNext`,
  `runningOutIsSaidOnceUntilAnHourHasPassedWithNoHold`,
  `RadarLinkAwakeTest.aRadarThatFailsEveryHandshakeSpendsTheRationOnceAndIsStillTried`,
  `theLockOutlastsTheSlowestConnectionThatStillStreams`).
- **A sighting or a pairing of the awaited radar ends the reconnect wait at
  once.** The scan reports a radar once as it comes on, and the wait is a
  plain `delay`. One heard during an attempt counts when that attempt ends,
  since a radar switched off and on can be heard before Android calls the old
  link dead. One from before the radar streamed does not. The cache replay is
  neither
  (`RadarLinkAwakeTest.aSightingEndsTheWaitAtOnceAndLeavesTheBackoffAsItWas`,
  `aPairingEndsTheWaitToo`,
  `aSightingWhileTheConnectionIsAwaitedEndsTheWaitAfterItFails`,
  `aSightingDuringTheStreamEndsTheWaitAfterIt`,
  `aSightingEndsTheWaitAfterARadarThatNeverStreamed`,
  `aSightingFromBeforeTheRadarStreamedDoesNotShortenTheWaitAfterIt`,
  `aStartThatIsNeitherLeavesTheWaitAlone`,
  `RadarConnectServiceTest.aSightingAndAPairingEachEndTheWaitForTheRadar`).
  A pause stops no running loop, so during one a sighting still counts for the
  radar its loop awaits. It starts nothing and moves no link
  (`RadarConnectServiceTest.aSightingDuringAPauseEndsTheWaitToo`). It does
  name a guess's radar, so a later sighting of another does not take the link
  (`RadarLinkChoosingRadarTest.aGuessSightedDuringAPauseKeepsItsLinkFromALaterSighting`).
- **A sighting ends at most one wait in 8 s and never resets the backoff.** A
  radar that connects, fails and is reported each time would otherwise be
  retried without a pause
  (`RadarLinkAwakeTest.aRadarSightedAfterEveryFailureIsNotRetriedInATightLoop`,
  `aSecondSightingEndsItsWaitEightSecondsAfterTheFirst`). One that comes
  sooner is waited out awake, to the end of the wait or of those 8 s
  (`aForcedReconnectDuringASightedWaitLetsThePhoneSleep`).
- Not closed: a backoff wait has no hold, so with no sighting it can outlast
  its time on a sleeping phone. A radar left on and failing at home can spend
  the ration before the ride, and the ride's first connection then has none.
  The ration is kept in memory, so a restarted service starts with a whole one.

## When the radar counts as up

- **The radar counts as up from its first data frame, not from service
  discovery or the handshake.** `RadarLinkController` calls `markLinkOpen` at
  discovery (for the radio-link readers listed on `radarGattActive`) and
  `markConnected` once, on the first V2 or legacy frame. Moving
  `markConnected` earlier makes a radar that fails every handshake read as
  up: the drop cue and the no-radar warning go silent while the rider has no
  rear cover. No alert about rear cover reads `radarGattActive`; the one
  alert that reads it is the radar-left-on alarm, which holds while a link is
  open, for up to `RadarLeftOnDecider.LINK_HOLD_MAX_MS` after the drop,
  because an open link means the phone heard a radar again. The
  `RadarLinkState.radarGattActive` KDoc says what each alert reads, and the
  two ways the flag reaches the dashcam alarm: the radar-left-on check it
  holds for, and the dashcam probe backoff.
  `RadarLinkStreamingTest` (`...IsNeverMarkedUp`) and the
  coordinator's abort-loop tests pin it. A frame read while a watchdog
  teardown waits for its answer still reaches the decoder, and its targets
  reach the state bus the overlay draws from. It does not mark the radar up
  (`RadarLinkFakeRadarTest.aFirstFrameDuringTheWaitDoesNotMarkTheRadarUp`).
  A link already lost when the app acts on its answered discovery is not
  marked open (`aLinkLostAsItsDiscoveryIsAnsweredNeverReadsOpen`).
  Not closed: a radar that
  sends one frame and then fails, every attempt, still counts as up each time.
- **The radar's return and its drop only queue the ride's end; no file write,
  notification or alarm of it runs on the link's threads, nor on the main one
  until the service stops.** `markConnected` runs before the first frame is
  decoded, so a save made there would hold the alerts for as long as the
  phone's storage took. `RideEndReporter.onRadarEdge` takes the link's state at
  the edge, and at a drop a wakelock, and passes the edges in order on a thread
  of its own. The service's stop passes any still queued on the main thread.
  The walk-away tick only asks that thread for a pass, so a save that hangs
  holds neither the dead-radar alert nor the other alarms the tick brings
  (`RideEndOffTheLinkTest.aHungSaveHoldsNoFrameOfAReconnect`,
  `aHungCheckpointHoldsNoFrameOfAReconnect`,
  `aHungCheckpointHoldsNeitherTheDeadRadarAlertNorItsRepeat`,
  `aPairingRemovedWritesNothingOnTheMainThread`,
  `RideSaveServiceTest.aRadarEdgePassedLateIsJudgedOnWhenItHappened`), and the
  journal says a pass is held up
  (`RideSaveServiceTest.aRideEndHeldUpIsLoggedOnceWithItsWaitSoFar`). The price
  is that the frames which come before a new ride's statistics start count for
  no ride, or for the one before if its drop was still queued as they came.
- **A line for the connection log is only queued, and a thread of the log's own
  writes it.** The link's threads, the walk-away tick and the ride's end all
  write lines, and a file that hangs holds none of them
  (`RideEndOffTheLinkTest.aHungConnectionLogHoldsNoFrameOfAReconnect`,
  `aHungConnectionLogHoldsNeitherTheDeadRadarAlertNorItsRepeat`,
  `LinkEventJournalTest.aFileThatHangsHoldsNoThreadThatLogs`). The newest 600
  lines wait for it meanwhile, and a line counts any older ones lost
  (`aFileThatHangsLeavesTheNewestSixHundredLinesWaiting`), with those a write
  that failed lost (`linesTheFileDoesNotTakeAreCountedOnceItTakesThem`). A
  process killed outright can lose its last moment's lines. The service's stop
  and a crash wait for them, about a second at most
  (`RideSaveServiceTest.aStoppedServiceHasWrittenItsLogToItsLastLine`,
  `CrashLoggerChainingTest.theLinesLoggedJustBeforeACrashAreWritten`,
  `LinkEventJournalTest.aFileThatHangsDoesNotHoldAThreadThatWaitsForIt`).
- Not closed: the capture log is written on the thread that logs, one line at a
  time. So with it on, a write that hangs while the file is open holds the
  radar's frames, and the walk-away tick at its next line, with the dead-radar
  alert. Closing the file holds no thread that logs
  (`CaptureLogManagerTest.aCloseThatHangsHoldsNoThreadThatLogs`), but the link
  tries no reconnect until the close is done. One of 5 s or more, by the
  phone's awake time, is journalled when it ends
  (`RadarLinkCaptureLogTest.aSlowCaptureLogCloseIsJournalledWithItsLength`,
  `theLoopsOwnSlowCaptureLogCloseIsJournalledToo`). The close inside
  `CaptureLogManager.open`, of a setup transcript whose rider has switched
  capture logs off, is not. A crash waits for a write or a close that hangs,
  with no limit, before its report is written, and so does the Debug screen's
  Share of a capture log, on the main thread (`CaptureLogManager.flushNow`).
  "Stop scanning" waits on the main thread, with no limit, for either and for a
  save that hangs (`RideEndReporter.onStop`). During a wait on the main thread
  Android can report the app as not responding; the ride is in the checkpoint
  if that write landed.
- **Until a link's first V2 frame is decoded, V2 frames are dropped undecoded
  while the newest received is more than 2 s old.** Frames wait while the
  handshake's last reads go unanswered, so a radar that died there would
  otherwise read as up, with its last targets drawn, until the link ended
  (`RadarLinkFakeRadarTest.aRadarThatDiesDuringTheHandshakesLastReadNeverReadsUp`).
  A radar still sending is marked up as the handshake ends
  (`aRadarStreamingThroughASlowHandshakeReadsUpAsItEnds`). One that had only
  gone quiet is marked up at its next frame
  (`aRadarQuietAsItsHandshakeEndsReadsUpAtItsNextFrame`). After the first, no
  frame is dropped for its age
  (`RadarLinkStreamingTest.aFrameReadLateMidStreamStillReachesTheBus`). A
  capture log still holds the dropped frames, so a replay can show targets the
  rider never saw.
  Not closed: a radar that dies in the handshake's last 2 s still reads as up
  until the link ends (`aRadarHeardInTheHandshakesLastTwoSecondsReadsUp`). And
  a radar that only went quiet can have had its one full status frame dropped,
  if it is stopped and sends no other: the app then has no radar speed until
  the next one, as for a radar that never sent it.
- A V2 link that streamed and sent device-status frames, none of them the
  full 6-byte one that carries the speed, journals `radar V2 stream ended
  with no bike speed` as it ends. A link that sent no status frame, or a full
  one the app decoded, journals nothing, and nor does the legacy stream
  (`RadarLinkEndJournalTest.aV2LinkWhoseStatusFramesAreAllSparseJournalsThatItHadNoBikeSpeed`,
  `aV2LinkThatSentNoStatusFrameJournalsNoSuchLine`,
  `aV2LinkThatSentAFullStatusFrameJournalsNoSuchLine`,
  `RadarLinkLegacyStreamTest.aLegacyLinkJournalsNoBikeSpeedLine`). Read it with care: a healthy radar
  can write it too when the link ends after a sparse frame and before the
  first full one, which can be seconds at a stop.
- A V2 frame whose header sets a bit in `RadarV2Decoder.UNSEEN_HEADER_BITS`
  is still decoded as its kind, never dropped for it
  (`RadarV2DecoderTest.aFrameWithAnUnseenHeaderBitIsDecodedAndNoted`,
  `everyUnseenBitIsCollectedFromEveryKindOfFrame`). Each frame that adds a
  bit journals `radar V2 unknown header bits so far 0x..` with every such
  bit seen so far on the link, and the link's end, whether the radar or the
  app ended it, journals them again; a new link starts with none
  (`RadarLinkEndJournalTest.aV2LinkWithAnUnseenHeaderBitJournalsIt`,
  `aV2LinkTheAppEndsJournalsTheHeaderBitsToo`,
  `aV2LinkWithOnlyKnownHeadersJournalsNoSuchLine`). A process killed
  mid-link leaves only the first kind of line. The value is a `0x` word of
  two hex digits, which the journal's masking keeps. Deliberately, the lines
  do not say which frames carried the bits, and nothing stores them outside
  the journal, so a diagnostic bundle carries them only while they are among
  its newest 40 lines, and a problem report while they are among its newest
  30: a capture log, when on, holds every header.

## Connect-time writes and the tail-light failure report

- **The decode loop starts straight after the handshake, and the
  connect-time writes run beside it in one setup job per connection.** The
  job sends the 2f14 subscribe, then the debug 2f12 one, then the tail-light
  set. Each try of the set can run to the 5 s op timeout. No frame waits for
  an unanswered write, so no alert does
  (`RadarLinkSetupJobTest.aSlowTailLightSetDoesNotHoldTheRadarFrames`,
  `anUnansweredLightStateSubscribeDoesNotHoldTheRadarFrames`,
  `theFirstFrameMarksTheRadarUpDuringASlowLightSet`,
  `theLightStateSubscribeGoesOutBeforeTheFirstLightWrite`,
  `theDebugProbeSubscribesBothSettingsCharacteristicsBeforeTheLightSet`,
  `theDebugProbeAloneSubscribesBothSettingsCharacteristics`). The legacy
  stream's battery read runs beside its loop the same way
  (`RadarLinkLegacyStreamTest.aLegacyBatteryReadWithNoAnswerDoesNotHoldTheLegacyFrames`), and a legacy
  link's jobs end with it (`aLegacyLinkThatEndedLeavesNoWatchdogBehind`).
  - **Neither a granted app nor the debug probe can write to the radar
    before the subscribes.** Their handles are installed after them
    (`RadarLinkSetupJobTest.nothingIsWrittenToTheRadarBeforeItsSubscribesGoOut`). The granted-app
    handler is not installed at all once the link has ended
    (`aLinkLostDuringTheSubscribesLeavesNoHandlerForAGrantedApp`); no test
    covers the debug probe's handles in that case.
  - **The data-flow watchdog counts silence only once the setup job has
    ended**, from when it ended. A radar may hold its stream while a write
    goes unanswered, and that must not cost it the link. A radar that never
    streams, or stops during the setup, is torn down at the first tick past
    the stall window after the setup ends
    (`aSilentRadarIsTornDownAStallWindowAfterTheSetupEnds`,
    `aStreamThatStopsDuringASlowSetupIsTornDownAStallWindowAfterIt`,
    `aStreamThatStopsAfterASlowSetupIsStillTornDown`). The setup job adds no
    duration of its own: the wait is its writes' op timeouts and retry gaps.
  - **A teardown the stack does not answer is ended by the app 2 s
    later.** The V2 watchdog waits `DISCONNECT_ANSWER_MS` (2 s) for the
    disconnect's answer. Then it marks the link down, journals
    `radar disconnect not answered in 2000ms; link closed` and closes the
    GATT
    (`RadarLinkFakeRadarTest.aWatchdogTeardownTheStackNeverAnswersStillEndsTheLinkAndReconnects`,
    `anUnansweredTeardownReadsDownTwoSecondsLater`,
    `RadarLinkWatchdogTest.watchdogTearsDownSilentV2Stream`). The
    legacy stream's watchdog does the same
    (`watchdogTearsDownSilentLegacyStream`). A disconnect call that throws
    is taken as not sent, so no answer is awaited: the watchdog ends the
    link at once, and the line names the exception
    instead, as in `radar disconnect threw SecurityException; link closed`
    (`aV2WatchdogDisconnectThatThrowsIsJournalledAsThrown`,
    `aLegacyWatchdogDisconnectThatThrowsIsJournalledAsThrown`). An answer
    that lands as the wait ends leaves no `not answered` line
    (`anAnswerAsTheWaitEndsLeavesNoNotAnsweredLine`). Ending the link starts
    a reconnect attempt. Whether that attempt reaches the radar is up to the
    radar and the stack.
    Of the stack's answer and the app's own end, only the first marks this
    link down; a later one adds nothing. So an answer that comes after the
    link closed adds no drop edge to the next link
    (`RadarLinkFakeRadarTest.aLateAnswerAfterTheFallbackAddsNoEdgeToTheNextLink`).
    The same holds
    for an answer that comes after a forced reconnect or a pin move
    (`RadarLinkFakeRadarTest.aForcedReconnectMidStreamClosesTheLinkAndANewStartStreams`,
    `RadarLinkChoosingRadarTest.aPinMovedWhileStreamingEndsTheOldLinkBeforeThePinnedOneOpens`).
  - **A failed set is reported only after the radar streams again.** After a
    last try that went unanswered or was refused, the journal line
    `applied=false`, the notification and the tone wait for a V2 frame;
    frames the loop counted before the failure do not count. Nothing is
    reported if the link ends first or the app ends it
    (`RadarLinkTailLightAutoModeTest.anAutoModeWriteTheRadarRefusesIsJournalledAsRefused`,
    `RadarLinkSetupJobTest.threeUnansweredTriesOnAStreamingLinkReportTheFailure`,
    `framesBeforeTheFailureDoNotReportIt`,
    `RadarLinkTailLightAutoModeTest.aFrameAfterTheAppEndedTheLinkReportsNoFailure`,
    `aFrameConsumedDuringTheDropReportsNoFailure`). The notification has its
    own text about the light rather than the connection, expanding to both
    sentences
    (`ServiceNotificationsTest.theRadarLightFailureSaysToCheckTheLightAndShowsInFull`).
    With no cue sounding, no pause holding and no call on (`AUDIO_DESIGN.md`,
    "When the audio steps back"; `AlertBeeper.cueSounding`), it is posted
    once without a silent marking, so it alerts as its channel is set to,
    and the tone plays. Otherwise it is posted marked silent at once, then
    again in the same slot without the marking, with the tone, once nothing
    holds. No test checks what a phone then plays (`AUDIO_DESIGN.md`). A link
    that ends or that the app ends during the wait leaves the silent post
    only, and a service that stops sounds nothing
    (`ServiceNotificationsTest.theRadarLightFailureIsPostedSilentThenAlertingInPlaceAndTheDashcamsAlerts`,
    `RadarLinkTailLightReportTest.aFailureWithNothingInTheWayIsPostedOnceAndSoundsOnce`,
    `aHeldFailureIsPostedSilentlyThenAgainWithItsTone`,
    `aHoldEndingAsTheRadarDisconnectsPostsNothingMore`,
    `aHoldEndingAfterTheAppEndedTheLinkPostsNothingMore`,
    `aHeldFailToneNeverSoundsOnceTheBeeperIsReleased`). A service that stops
    takes an entry already posted out of the shade
    (`BikeRadarServiceWakeLockTest.theTailLightFailureDoesNotOutliveTheService`).
    A failed dusk/dawn switch is reported like the connect-time set
    (`RadarLinkTailLightSwitchTest.aFlipTheRadarRefusesIsReportedToo`).
    The alert goes out once per fault per ride, a ride being the app's own:
    a radar that streams again after an off-episode of at least 30 minutes
    (`RideSummaryNotificationDecider.NEW_RIDE_GAP_MS`) starts a new one
    (`RadarLinkState.newRideAtConnect`), whatever the rider's **Count as
    parked after** time. After the alert, any failure
    in the same ride is posted silent at once, with no tone and no wait,
    until a tail-light write lands or a new ride starts
    (`RadarLinkTailLightReportTest.aRepeatFailureOnALaterConnectionOnlyUpdatesTheEntry`,
    `aRepeatFailureWhileACueSoundsIsPostedAtOnceAndNeverAgain`,
    `aFailureOnANewRideAlertsInFullAgain`,
    `aFailureAMinuteShortOfTheNewRideGapOnlyUpdatesTheEntry`,
    `theNewRideGapIsNotTheRidersParkedTime`; the re-arm comes before the new ride's
    first frame is counted, `aNewRideIsReArmedBeforeItsFirstFrameCanReport`).
    Two reports held together alert once
    (`twoReportsHeldTogetherAlertOnceAndSoundOnce`). Only a report that
    alerts writes a line of its own, `radar light <phase> mode=<mode> alerted`
    (`aFailureWithNothingInTheWayIsPostedOnceAndSoundsOnce`; a repeat writes
    none, `aRepeatFailureOnALaterConnectionOnlyUpdatesTheEntry`). A report
    that ends with no alert leaves the next failure to alert
    (`aHoldThatEndsWithTheLinkLeavesTheNextFailureToAlert`). A write that
    lands, the auto-mode's or a granted app's, takes the notification out of
    the shade and lets the next failure alert; a refused one and a press on
    the light's button do neither (`aLandedSetTakesTheFailureOffTheShade`,
    `aFailureAfterALandedSetAlertsAgain`,
    `aGrantedAppsLandedWriteTakesTheFailureOffTheShadeAndRearmsItsAlert`,
    `aGrantedAppsRefusedWriteLeavesTheFailureInTheShade`,
    `aPressNeitherTakesTheFailureOffTheShadeNorRearmsItsAlert`). A write
    that lands after a failure, before the frame that would report it,
    leaves that report nothing to send: no `applied=false` line, post or tone
    (`aSwitchThatLandsBeforeTheFrameLeavesTheFailureUnreported`). One that
    lands during the report's hold comes after its `applied=false` line and
    its silent post; the landing takes the entry out of the shade, and no
    alerting post or tone follows
    (`aSwitchThatLandsDuringTheHoldStandsTheHeldReportDown`,
    `aGrantedAppsWriteThatLandsDuringTheHoldStandsTheSwitchsReportDown`).
  - **Two journal lines mark a set that the link's end stopped.**
    `ended with the link` marks one the end cut short mid-try or whose last
    try it failed, for example through a drop or a pin move
    (`RadarLinkTailLightAutoModeTest.aLinkLostDuringTheLightSetSoundsNoLightFailure`,
    `RadarLinkTailLightSwitchTest.aPinMovedDuringTheLightSetLeavesNothingOfTheOldLinksSet`,
    `RadarLinkTailLightAutoModeTest.aLastTryTheDropFailsEndsWithTheLink`). `failed before the link ended`
    marks one whose tries had all failed and whose link then ended before
    the next frame, for example through a drop or a watchdog teardown
    (`RadarLinkSetupJobTest.aSilentRadarIsTornDownAStallWindowAfterTheSetupEnds`,
    `RadarLinkTailLightAutoModeTest.aFrameConsumedDuringTheDropReportsNoFailure`). A watchdog teardown
    cannot cut short the connect-time set, since the watchdog counts only
    after it (`RadarLinkSetupJobTest.aSilentRadarIsTornDownAStallWindowAfterTheSetupEnds`); it can
    end a report's wait or a dusk/dawn switch.
  - **The connect-time set does not overwrite a choice a granted app makes on
    that connection.** It makes no further try once the app has asked, even if
    the app's own write then fails, and nothing is reported then
    (`RadarLinkTailLightAutoModeTest.aGrantedAppsChoiceStandsOverTheConnectTimeSet`,
    `aGrantedAppsUnansweredWriteStillStopsTheConnectTimeSet`,
    `RadarLinkTailLightHoldTest.aGrantedAppsChoiceStandsOverTheHeldMode`). A dusk/dawn
    switch still overwrites it, deliberately, once the setup job has ended
    (`RadarLinkTailLightSwitchTest.aDuskSwitchStillWritesAfterAGrantedAppSetTheLight`).
  - A press on the radar's light button stops the set or a dusk/dawn switch
    before its next try. When the try in flight then fails, the press leaves
    no light line (`RadarLinkTailLightAutoModeTest.aPressBeforeTheFirstTryStopsTheSet`,
    `RadarLinkTailLightSwitchTest.aPressDuringTheLightRetriesEndsThem`,
    `aPressDuringTheSecondTryEndsTheRetries`,
    `aPressDuringTheLastTryReportsNoFailure`,
    `aPressDuringADuskSwitchLeavesNoLightLine`). A try whose answer reaches
    the set after the loop has read a press journals `answered after the
    rider changed the light`, not `applied=true`, and neither takes a failure
    entry out of the shade nor re-arms its alert
    (`aSetAnsweredAfterAPressIsNotJournalledAsApplied`,
    `aDuskSwitchAnsweredAfterAPressIsNotJournalledAsApplied`,
    `aSetAnsweredAfterAPressLeavesTheFailureInTheShadeAndItsAlertSpent`). A
    repeat of the unchanged light state during a write is not a press
    (`theUnchangedLightStateDuringASetIsNotAPress`).
    When a press and a write cross, the phone cannot tell which mode the
    radar ended in, because the radar never reports a type the app set, and
    the app deliberately does not write the rider's mode back on that link
    (`aPressWhileTheSetAwaitsItsAnswerHoldsAutoModeOff`). A press after
    a failed try of the set or of a switch, or an app's request after a failed
    connect-time set, before the frame that would report it, leaves no report
    (`RadarLinkTailLightAutoModeTest.aPressAfterAFailedSetReportsNothing`,
    `RadarLinkTailLightSwitchTest.aPressAfterAFailedDuskSwitchReportsNothing`,
    `RadarLinkTailLightAutoModeTest.aGrantedAppsRequestAfterAFailedSetReportsNothing`). The same holds
    while a report's alert waits for a cue, a pause or a call: the press,
    or for the connect-time set an app's request the radar refuses, leaves
    the silent post with no alert and no tone
    (`RadarLinkTailLightReportTest.aPressDuringTheHoldLeavesTheSilentPostOnly`,
    `aPressDuringTheHoldLeavesADuskSwitchsSilentPostOnly`,
    `aGrantedAppsRequestDuringTheHoldLeavesTheSilentPostOnly`); a request
    that lands takes the entry out of the shade, as the writes above do.
    An app's request the radar refuses, whether made before a switch, after
    its failed try or while its alert waits, never stops that switch's
    failure report
    (`RadarLinkTailLightSwitchTest.aGrantedAppsRequestBeforeADuskSwitchLeavesItsFailureReported`,
    `aGrantedAppsRequestAfterAFailedDuskSwitchLeavesItReported`,
    `RadarLinkTailLightReportTest.aGrantedAppsRequestDuringTheHoldStillLeavesADuskSwitchReported`); one
    that lands ends it as any landed write does
    (`aGrantedAppsWriteThatLandsDuringTheHoldStandsTheSwitchsReportDown`). A
    dusk/dawn switch waits for the setup job
    (`RadarLinkTailLightSwitchTest.aFlipDueDuringTheInitialSetComesAfterIt`). It writes nothing if the
    rider has turned the tail light's auto-switch off by then
    (`theDuskSwitchWritesNothingOnceTheAutoSwitchIsOff`). So turning it off
    during a link stops the switch at once, though a press still counts
    (`RadarLinkTailLightHoldTest.aPressWhileTheAutoSwitchIsOffForPartOfALinkCounts`),
    while turning it on takes effect at the next connection, deliberately,
    since the rider may not have picked a mode or granted a location yet; no
    test pins that last part.
    The light baseline and the hold's time limit are reset before the job
    and the loop start
    (`RadarLinkTailLightAutoModeTest.aLightStateWaitingAtTheLoopsStartIsTheNewLinksBaseline`).
    In the journal the light line can follow "radar V2 stream live".
  - A press holds auto-mode off on that radar across reconnects, until its
    link has been down for the rider's **Count as parked after** time
    (`Prefs.radarLongOfflineThresholdMinutes`, 5 minutes unless changed). It
    is read at the connect that applies it, and counted from the end of the
    last connection that completed its handshake
    (`RadarLinkTailLightHoldTest.aParkedTimePickedWhileTheRadarIsOffIsTheOneItsPressIsHeldFor`,
    `RadarLinkTailLightAutoModeTest.aFailedAttemptDoesNotRestartThePressesTimeLimit`,
    `aPressHoldsAcrossAFailedAttemptInsideItsTimeLimit`). Another radar
    connecting ends the hold too, and so does this one connecting with the
    auto-switch off. The journal says which of these three it was, once
    (`radar light press forgotten: ...`,
    `RadarLinkTailLightHoldTest.theAutomaticModeReturnsOnceTheRadarHasBeenOffTheParkedTime`).
    A failed light-state subscribe ends it too, as below, and so does the
    service stopping, since it is kept in memory only; no test pins that last
    one.
  - **While a press holds, each connect goes back to the mode it picked**, in
    place of the automatic one, since a radar switched off and on can come
    back in its first mode. After a short loss with the radar left on, that
    usually writes the mode it already shows. It is the same connect-time set,
    so it stops and reports as above, and its journal lines say `HELD` where
    the automatic ones say `DAY` or `NIGHT`
    (`RadarLinkTailLightHoldTest.aPressedModeIsSetAgainOnceAfterAShortOffAndOn`,
    `aSecondShortOffAndOnSetsThePressedModeAgainToo`,
    `aPressDuringTheHeldSetStopsItAndIsTheOneSetNext`,
    `aHeldModeTheRadarRefusesIsReportedOnceByName`,
    `theSunsetSwitchStaysHeldAfterThePressedModeIsSetAgain`). It does not
    wait for the radar's light state or compare with it, deliberately: a type
    the app sets never shows there, so a second restart would look like none.
    A press before the link's first light state is read goes unseen, so the
    older one stays held and is the one set, on this connect or the next
    (`aPressBeforeALinksFirstLightStateGoesUnseen`).
    - Every press the app reads moves the hold, one back to the link's first
      slot too (`pressesRoundToTheFirstModeSetThatOneAgain`).
    - A granted app's mode that the radar accepts within the app's wait, while
      a press holds, takes the pressed mode's place, Off included, so the next
      connect does not overwrite it. A press made while the app's write awaits
      its answer wins, and with no press held an app's mode holds nothing
      (`aGrantedAppsModeSetAfterAPressIsTheOneSetNext`,
      `aGrantedAppsOffAfterAPressIsNotSetAgain`,
      `aPressWhileAGrantedAppsWriteAwaitsItsAnswerWins`,
      `aGrantedAppsUnansweredModeLeavesThePressHeld`,
      `aGrantedAppsModeWithNoPressHoldsNothing`).
    - Off and a type the app does not know hold auto-mode off but are never
      set again, so a hold turns no light off at a connect
      (`aPressToOffIsNeverSetAgain`,
      `aPressToAModeTheAppDoesNotKnowIsNeverSetAgain`).
    - The hold names its radar, so another radar never gets the mode, however
      it takes the link (`aRadarStartedWithNoLoopRunningGetsNoModeHeldOnAnother`,
      `RadarLinkChoosingRadarTest.theNewRadarsLightIsNotHeldByAPressOnTheOldOne`,
      `aStartForAPairedRadarEndsALinkToAnUnpairedOne`).
    - A connect with the auto-switch off drops the hold, since that link's
      presses go unseen
      (`RadarLinkTailLightHoldTest.aConnectWithTheAutoSwitchOffDropsThePressedMode`).
      So does a light-state subscribe that fails, or has no characteristic to
      go to, though that link still sets the held mode, and it journals
      `radar light state subscribe failed`. A press that arrives all the same
      is held, and a link that ends before the subscribe's answer keeps the
      hold
      (`aRefusedLightStateSubscribeEndsTheHoldWithItsLink`,
      `aRadarWithNoLightStateEndsTheHoldWithItsLink`,
      `aPressThatArrivesThoughTheSubscribeFailedIsHeld`,
      `aLinkLostDuringTheLightStateSubscribeKeepsTheHold`).
