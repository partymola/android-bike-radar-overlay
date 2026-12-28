# Front camera link

What the front camera's link, its light set and failure report, and the
dashcam walk-away alarm's probe must not do, and the test that pins each.
[`AGENTS.md`](AGENTS.md) has the build and test commands.

## How the walk-away alarm hears the camera

- **The dashcam walk-away alarm hears the camera only through a battery read
  it answered or its established light link, never through
  `BatteryStateBus`**, which sightings with no contact also stamp
  (`RadarLinkCoordinatorTest.aSightingWithNoContactIsNotHeard`). While the
  alarm can still sound (`RadarLinkCoordinator.dashcamAlarmCanSound`) the
  probe starts the next read on the first 2 s tick at least 2 s after the
  camera was last heard, so a camera answering within the 15 s read timeout is
  never older than the alarm's 20 s while both loops run on time
  (`DashcamProbeTest.anArmedProbeKeepsACameraThatAnswersInsideTheAlarmsWindow`,
  `DashcamHeardWindowTest`, whose harness runs both loops in virtual time).
  The walk-away wakelock keeps them on time until the alarm first sounds;
  after that a walk-away tick more than two ticks after the one before counts
  as a wake, and the camera's unheard time counts from the first wake after
  each hearing, or from every wake while the alarm is snoozed, giving its read
  20 s to land (`aLateWakeAfterTheAlarmSoundedDoesNotEndIt`,
  `repeatedShortWakesDoNotHoldOffTheStopOfACameraThatWentOff`,
  `shortWakesDuringTheSnoozeDoNotCostTheReminder`). Its answer runs
  the walk-away tick at once while the alarm can sound, so the repeat can sound
  on a phone that sleeps between reads, provided the answer's callback keeps it
  awake that long (`RadarLinkCoordinator.onDashcamAnswered`,
  `aCameraStillAnsweringAcrossRepeatedLongSleepsSoundsItsRepeat`). Failed reads with a radar
  link open back off from 2 s and can pass the bound. It holds only because the
  read's in-flight guard ends before its Home Assistant send
  (`BatteryReaderTest.aSlowPublishDoesNotHoldTheNextRead`); that send goes
  out only on a change or the 5 min heartbeat (`HaPublisher.sendBattery`).
- **A device not paired gets no battery read**, the probe's included
  (`BatteryReader.doReadBattery`,
  `BatteryReaderTest.aDeviceNotPairedGetsNoBatteryRead`), so the alarm does not
  hear an unpaired camera. Android tries an address it never paired with the
  wrong address type, gives up after 30 s, and can drop the app's working link
  to the camera, paired meanwhile, with it (measured on an emulator with a
  simulated camera, not on a phone). An empty paired list refuses the read too
  (`BatteryReaderTest.withNothingPairedNothingIsRead`).
- **"Remind in 2 min" wakes a sleeping phone and takes the walk-away wakelock
  again**, since the camera has to answer a read before the reminder can sound
  (`DashcamAlarmServiceTest.aRemindersAlarmWakesThePhoneAndTheCamerasAnswerSoundsIt`,
  `DashcamHeardWindowTest.aReminderKeepsASleepingPhoneAwakeUntilTheCameraAnswers`).
- **A sounding alarm stops at the next tick when the rider switches it or the
  camera off in Settings, or clears the pick**
  (`switchingTheAlarmOffStopsItSounding`,
  `switchingTheCameraOffInSettingsStopsItSounding`,
  `clearingTheCameraPickStopsItSounding`); settings that are not its own do
  not (`settingsThatAreNotItsOwnLeaveItSounding`). It also stops when the camera
  ends its link or has not been heard for 20 s, which is how it ends with
  Bluetooth off (`bluetoothOffWhileItSoundsStillLetsItStop`). The app's own
  holds keep it from starting and must not stop it once it sounds: a camera
  name not resolved
  (`RadarLinkCoordinatorTest.aCameraWhoseNameCannotBeResolvedDoesNotStopTheAlarm`),
  a radar-left-on check pending, that alarm owning the off-episode, and
  Bluetooth off. Of the settings, only its own switch stops the radar-left-on
  alarm (`RadarLeftOnAlarmTest.itsSwitchTurnedOffStopsItSoundingOnce`,
  `RadarLeftOnAlarmTest.theDashcamsSwitchesDoNotStopIt`).

## The link's start and end

- **A discovery request the camera leaves unanswered ends the attempt on the
  bound it shares with the radar** (`ServiceDiscovery`; "Service discovery" in
  [`RADAR_LINK.md`](RADAR_LINK.md);
  `CameraLightLinkControllerHarnessTest.aDiscoveryThatNeverAnswersEndsTheAttemptAMinuteAfterTheConnect`).
- **The link-up mark belongs to one connection.** Each connection clears only
  its own, so a late end of an old one leaves a newer link up
  (`aLateDisconnectFromTheOldConnectionLeavesTheNewLinkActive`).
- **A new loop starts only after the old one's teardown.** The loop lock makes
  a start during a stop wait for it, so the alarm hears the old link end and
  the loop end before the new link's handshake
  (`anOldLoopsTeardownEndsBeforeANewLoopStarts`). Without it, the old loop's
  end lands on a live camera and the alarm counts its link as ended.
- **A camera unpaired in Android's settings is let go.** The running loop ends,
  connected, waiting or between attempts
  (`DeviceStarter.onDeviceUnbonded`,
  `DashcamSwitchOffServiceTest.aCameraUnpairedWhileItsLinkWaitsIsLetGo`,
  `CameraLightLinkControllerHarnessTest.aConnectedCameraUnpairedHasItsSessionEnded`,
  `CameraLightLinkControllerHarnessTest.aCameraUnpairedBetweenAttemptsIsNotConnectedAgain`).
  One left running reconnects to the unpaired camera and sets its light, and a
  connected camera does not advertise, so it cannot be paired again (measured
  on an emulator with a simulated camera, not on a phone). Only the unpairing
  broadcast for a device the paired list no longer holds does this
  (`DashcamSwitchOffServiceTest.aLateUnpairingOfACameraStillPairedLeavesItsLinkAlone`,
  `DashcamSwitchOffServiceTest.unpairingAnotherDeviceLeavesTheCameraLinkAlone`).
  The loop itself does not read the list: an empty one may be Bluetooth off,
  and the camera may have been the only device on it. A paired camera picked
  during the session is then waited for
  (`DashcamSwitchOffServiceTest.theCameraPickedDuringASessionStartsAsTheOldOneIsUnpaired`).
- **No sighting or cache replay starts a link to a camera the paired list
  lacks.** Unlike the radar's gate, an empty list refuses it too, or a camera
  that was the only device on it, unpaired with the app closed, would be taken
  back at the next start (`DeviceStarter.scheduleRead`,
  `DashcamSwitchOffServiceTest.aCameraUnpairedIsNotTakenBackAtTheNextStart`).
  A paired camera loses nothing: with Bluetooth off the list reads empty, and
  the camera is started from the list as Bluetooth comes on
  (`DashcamSwitchOffServiceTest.bluetoothComingOnWaitsForAnUncachedCamera`). In
  AOSP, Android 12 to 16, the list is loaded before the adapter reports on.
  The journal says once that the picked camera is not paired, and never with
  Bluetooth off
  (`DashcamSwitchOffServiceTest.aPickedCameraThatIsNotPairedIsJournalledOnceUntilItIsPaired`,
  `DashcamSwitchOffServiceTest.withBluetoothOffACameraIsNotJournalledAsNotPaired`).
- **Unpairing the camera forgets its light's state**, a press held for it
  included, so a rider who pairs it again to put the light right gets it set.
  An unpairing heard only after the camera is paired again does this too, from
  the next loop on (`CameraLightLinkController.forgetLight`,
  `DashcamSwitchOffServiceTest.aPressDoesNotOutliveTheCamerasPairing`,
  `DashcamSwitchOffServiceTest.aPressDoesNotOutliveAnUnpairingHeardLate`).
- **A camera paired again starts its link afresh when it has no connection.**
  Its unpairing ended the loop, so the pairing starts one, whatever the
  camera's name, once no pause holds it
  (`DashcamSwitchOffServiceTest.aCameraPairedAgainWhileItsLinkWaitsIsConnectedAfresh`,
  `DashcamSwitchOffServiceTest.aCameraPairedAgainDuringAPauseIsConnectedAfreshWhenItEnds`,
  `DashcamSwitchOffServiceTest.aCameraWhoseNameTheScanDoesNotKnowIsWaitedForAsItIsPaired`,
  `DashcamSwitchOffServiceTest.aCameraPairedDuringAPauseWithNoLinkRunningWaitsForItsEnd`).
  A loop is still running when the unpairing was heard only after the camera
  was paired again. In AOSP, unpairing a device drops a connection still
  pending to it with no callback to the app (not measured on a phone), so that
  loop could wait for good. The pairing restarts it, during a pause too, since
  a pause stops no loop (`CameraLightLinkController.restartIfNotConnected`,
  `DashcamSwitchOffServiceTest.aCameraPairedAgainBeforeItsUnpairingIsHeardIsConnectedAfresh`).
  A camera that is connected, its handshake done or not, keeps its link
  (`CameraLightLinkControllerHarnessTest.aPairingLeavesACameraThatIsStillConnectingAlone`,
  `aPairingLeavesAConnectedCamerasSessionAlone`), and so does a loop for a
  camera the settings no longer want
  (`aPairingRestartsNoLoopButItsOwnCamerasWhileItIsWanted`), which the next
  rule ends.
- **A camera the settings no longer name is let go while the app still waits
  for it.** Switching the camera or its auto-switch off, or picking another,
  ends an attempt that has not finished its handshake
  (`CameraLightLinkController.dropUnlessWanted`,
  `CameraLightLinkControllerHarnessTest.aWaitingLinkToTheOldCameraDoesNotHoldUpTheNewOne`,
  `aCameraSwitchedOffDuringItsHandshakeGetsNoLight`,
  `DashcamSwitchOffServiceTest.switchingTheCameraOffDropsItsWaitingLink`). A
  paired camera named or switched on again is waited for at once, when a pause
  ends or Bluetooth comes on, or once the loop of the camera it replaces ends,
  since the scan reports a camera already on only once
  (`DeviceStarter.startCameraIfIdle`,
  `CameraLightLinkControllerHarnessTest.theCameraPickedDuringASessionCanStartAsTheOldLoopEnds`,
  `DashcamSwitchOffServiceTest.aLoopEndingForACameraNoLongerInUseIsFollowedByTheOneThatIs`,
  `DashcamSwitchOffServiceTest.switchingTheCameraBackOnWaitsForItAgain`,
  `DashcamSwitchOffServiceTest.aCameraSwitchedBackOnDuringAPauseIsWaitedForWhenThePauseEnds`,
  `DashcamSwitchOffServiceTest.bluetoothComingOnWaitsForAnUncachedCamera`).
  Bluetooth coming on first ends any loop still running, such as one started
  as it went off
  (`DashcamSwitchOffServiceTest.aCameraLoopStartedWithBluetoothOffStartsAfreshWhenItComesOn`). No
  camera link starts to the device the radar link would take, though the
  camera picker can name it, and pinning the camera as the radar ends a wait
  for it
  (`DashcamSwitchOffServiceTest.theRadarPickedAsTheCameraTooGetsNoCameraLink`,
  `DashcamSwitchOffServiceTest.pinningTheCameraAsTheRadarDropsItsWaitingCameraLink`,
  `DashcamSwitchOffServiceTest.aRadarNoPinNamesPickedAsTheCameraGetsNoCameraLink`).
  A camera already connected keeps that session until it drops, deliberately
  (`aConnectedCameraKeepsItsSessionWhenItIsSwitchedOff`), but a dusk or dawn
  switch that falls due after the change does not start
  (`theSunsetSwitchWritesNothingToACameraTheRiderSwitchedOff`,
  `theSunsetSwitchWritesNothingOnceTheAutoSwitchIsOff`). The next camera
  starts with none of the last one's light state
  (`aHeldPressForgottenForAnotherCameraIsJournalledOnce`,
  `theNextCamerasFirstModeIsNotReadAgainstTheLastOnes`).
- **A press of the light's button holds auto-mode off across reconnects until
  the camera has been off for the rider's parked time, or is unpaired.** The
  time is the setting "Count as parked after"
  (`Prefs.radarLongOfflineThresholdMinutes`, 5 minutes unless changed). It is
  read at the connect that applies it
  (`aPressIsForgottenAtTheParkedTimePickedWhileTheCameraIsOff`), and runs from
  the end of the last connection that completed its handshake, so a failed
  attempt does not start it over
  (`aFailedHandshakeDoesNotRestartThePressesTimeLimit`,
  `aPressHoldsAcrossAFailedHandshakeInsideItsTimeLimit`). The app does not set
  the pressed mode again at a reconnect, deliberately, unlike the tail light's
  (`aPressedModeIsNotSetAgainAtAReconnect`): a real camera switched off and on
  after a press came back in the pressed mode by itself, and setting it would
  go over a press made while the link was down. Past the time limit the last
  mode that landed is forgotten too, so no report before the next set lands is
  a press (`aCameraBackAfterTheParkedTimeIsNotReadAgainstItsLastSession`),
  while one made once the light is set still is
  (`aPressAfterAnEarlierLongDropHoldsAcrossAShortOne`). The camera's off time
  also decides when a new ride lets the failure alert sound again
  (`aFailedHandshakeInsideTheNewRideGapDoesNotRestartIt`).
- **The retry wait starts over after a connection that completed its handshake
  and that the app did not end** (`aGoodConnectionStartsTheWaitOver`). One
  ended by a GATT throw keeps growing it, or the throw would be retried every
  second for as long as it lasts (`aThrowAfterEveryHandshakeKeepsBackingOff`).
- **A sighting or a pairing of the awaited camera ends the retry wait at once,
  at most once in 8 s, and never resets the backoff**, by the radar's rule and
  its code (`ReconnectWait`; "A sighting or a pairing" in
  [`RADAR_LINK.md`](RADAR_LINK.md)). Past the parked time the wait can be 36 s
  by default, and the light would be set that late
  (`aSightingEndsTheWaitAtOnceAndLeavesTheBackoffAsItWas`,
  `aSecondSightingEndsItsWaitEightSecondsAfterTheFirst`,
  `aCameraSightedAfterEveryFailureIsNotRetriedInATightLoop`,
  `DashcamSwitchOffServiceTest.aSightingEndsTheWaitForTheCamera`). One heard
  during an attempt or a session counts when that ends, and one from before the
  handshake completed does not outlast the session
  (`aSightingWhileTheConnectionIsAwaitedEndsTheWaitAfterItFails`,
  `aSightingDuringTheSessionEndsTheWaitAfterIt`,
  `aSightingFromBeforeTheHandshakeDoesNotShortenTheWaitAfterTheSession`,
  `DashcamSwitchOffServiceTest.aPairingWhileTheCameraConnectsEndsTheWaitAfterItFails`).
  One during a pause, of another camera or of one no longer wanted changes
  nothing, nor does the cache replay
  (`DashcamSwitchOffServiceTest.aSightingDuringAPauseLeavesTheWaitForTheCameraAlone`,
  `aSightingOfAnotherCameraLeavesTheWaitAlone`,
  `aSightingOfACameraNoLongerWantedConnectsToNothing`,
  `aStartThatIsNoSightingLeavesTheWaitAlone`). No wakelock is taken for it,
  deliberately: a phone that falls asleep again sets the light later, while a
  late radar leaves the rear uncovered.
- **The battery reading in the handshake is published like a notify's.** The
  camera notifies its level only when it changes, and a sighting starts no
  battery read while this link runs. The dashcam probe still reads it beside
  the link, but only around a radar link, so without this Home Assistant and
  the home screen can wait for the next change
  (`theHandshakesBatteryReadIsSentWithNoNotify`,
  `aHandshakeThatAbortsAfterItsBatteryReadStillReportsTheBattery`).

## The dashcam light's set and its failure report

How `CameraLightLinkController` sets the front light and reports a failed set.
The tail light's equivalent is in [`RADAR_LINK.md`](RADAR_LINK.md). A test
named bare below is in `CameraLightLinkControllerHarnessTest`, and the radar
link's tests have some of the same names.

- **The initial set runs in a job of its own beside the notify loop, and the
  dusk or dawn switch waits for it.** An unanswered write holds neither a
  battery reading nor a mode-state notify
  (`anUnansweredLightSetDoesNotHoldTheCamerasNotifications`,
  `aFlipDueDuringTheInitialSetComesAfterIt`). The initial set's report is a
  job of its own too, so a cue holding the report does not hold the switch
  (`aSwitchThatLandsDuringTheHoldStandsTheHeldReportDown`). A link's end
  cancels its switch (`aSwitchOfALinkThatEndedNeverFires`). The switch wakes a
  sleeping phone (`theSunsetSwitchsAlarmSwitchesTheLightWithItsDelayStillToRun`),
  but no lock is taken for its write, deliberately, so one refused or
  unanswered at first can wait for the next wake. The tail light keeps its
  plain delay, because a streaming radar sends several frames a second, which
  is expected to keep the phone awake.
- **The camera's own report is not a press.** A camera reports its mode once
  because it was subscribed to, and then once for each change. On a real camera
  that first report came at a moment that varied around the first write, and
  carried either the camera's own mode or the one just written. Switched off
  and on after the app had set its light, it came back in another mode. So a
  press is a change from the last mode reported on the same connection, and the
  first report is none, wherever it falls (`CameraLightOverrideDecider.isChange`,
  `theMeasuredFirstConnectionSetsTheLightAndReadsNoPress`,
  `theMeasuredReconnectSetsTheLightAndReadsNoPress`,
  `theCamerasOwnReportBeforeThePlanIsNotAPress`,
  `theCamerasOwnReportBeforeTheWriteIsNotAPress`,
  `theCamerasOwnReportBeforeTheWritesAnswerIsNotAPress`,
  `theCamerasOwnReportAfterTheWritesAnswerIsNotAPress`,
  `theCamerasOwnReportReadAfterTheSetLandedIsNotAPress`), nor is a repeat of it
  (`theCamerasOwnReportRepeatedIsNotAPress`). Read as a press it holds off the
  light's set or its dusk or dawn switch
  (`theCamerasOwnReportDoesNotHoldTheSunsetSwitchOff`). A later change back to
  the camera's own mode is a press
  (`aPressBackToTheModeTheCameraCameUpInIsAPress`). Two presses are given up,
  deliberately: the first on a camera that sends no report of its own
  (`theFirstReportIsNotAPressHoweverLateItComes`), and one made while the link
  was down, whose report looks the same as the mode a camera came back on in,
  so the set goes over it.
- **A light-state subscribe that fails is journalled**, since no press on that
  connection is then seen (`aRefusedLightStateSubscribeIsJournalled`,
  `aCameraWithNoLightStateIsJournalled`). One the link's end failed is not, nor
  is one that threw, which has a line of its own
  (`aLinkLostDuringTheLightStateSubscribeJournalsNoFailure`,
  `aLightStateSubscribeThatThrowsIsJournalledAsTheThrowOnly`).
- **The journal says why the light was set or left alone**, in lines that start
  `camera light `: each set's outcome or that the link ended it, a connect that
  sets nothing because a press holds, each connection's first press, and why a
  held press was forgotten
  (`aSetWhoseLastTryADisconnectFailsIsJournalledAsEnded`,
  `aPressedModeIsNotSetAgainAtAReconnect`,
  `eachLinksFirstChangeOnTheCameraIsJournalled`,
  `aHeldPressForgottenAtTheParkedTimeIsJournalledOnce`). Unlike the tail
  light's, a set's `applied=false` does not wait for proof that the link still
  answers.
- **The camera's echo of the mode being written is not a press.** The echo
  can reach the notify loop before the write's answer reaches the set, so the
  loop does not read a frame carrying the mode held in `cameraLightSetting`
  as a press (`anEchoOfTheSetBeforeItsAnswerIsNotAPress`). Once a set has
  landed since the camera was last off for the parked time above, a change to
  neither the mode being written nor the last one that landed is a press
  (`aPressDuringASetIsStillAPress`); before one has, no frame is. A frame
  after a failed set is read against the last mode that landed
  (`aFrameAfterAFailedSetIsReadAgainstTheLastLandedMode`). The loop reads the
  setting before the last-written mode. A set stores the landed mode and then
  clears the setting, so read the other way round, a frame between the two
  sees the old landed mode and no setting and takes the echo for a press. No
  test reaches that order on a single-threaded dispatcher. A set clears only
  the setting it made, so a cancelled set of an old connection cannot clear a
  newer one's; no test reaches that case.
- **A press of the light's button does not stop the set's remaining tries,
  deliberately, unlike the tail light's.** The app cannot tell a press from any
  other change of mode the camera makes, and stopping on one would leave the
  light in that mode. The set can therefore land over the rider's choice; do
  not give it a stop on a press
  (`aPressDuringATryDoesNotStopTheRemainingTries`). Where an earlier set has
  landed, as above, a press still holds auto-mode off from the next
  connection (`aPressDuringASetIsStillAPress`) and ends the report, whether it
  lands while the set runs, before the proof read below is answered or during
  the hold
  (`aPressDuringTheSetLeavesTheAlertedEntryAsItWas`,
  `aPressWhileTheProofReadIsPendingReportsNothing`,
  `aPressDuringTheHoldLeavesTheSilentPostOnly`).
- **A failure is reported only after the camera answers a read of its battery
  characteristic since the failure.** The op queue reports a write the camera
  refused and one it never answered alike, so every failure waits on that
  read, which gives up at the queue's own op timeout
  (`unansweredWritesAreReportedOnceTheCameraAnswersARead`,
  `unansweredWritesAndAnUnansweredReadReportNothing`,
  `aRefusedSetWhoseFollowingReadGoesUnansweredReportsNothing`,
  `BleOpQueueHarnessTest.readTimesOutToNullWhenCallbackNeverArrives`). A read
  answered with an error status counts as no answer
  (`BleOpQueueHarnessTest.readCompletesNullOnGattError`; no test answers the
  proof read with one). A camera with no battery characteristic never
  reports, deliberately, since it cannot prove it answers
  (`aCameraWithNoBatteryToReadNeverProvesItAnswers`). On a phone, after a
  write the camera never answered, the platform's GATT client stays busy
  until its own timeout, so the read is usually refused at submit and nothing
  is reported. No test reaches that state; the late answer is the case
  `unansweredWritesAreReportedOnceTheCameraAnswersARead` covers.
- **A set the link's end failed reports nothing, nor does one on a link the
  app ended.** The disconnect callback flags the link down before it fails
  the pending write, and the report reads that flag and the app-ended one, so
  a report that wakes before the teardown reaches it stands down
  (`aLinkLostDuringTheLightSetSoundsNoLightFailure`,
  `aSetTheLinksEndFailedReportsNothingBeforeTheTeardownReachesIt`,
  `aReportWakingAsTheAppEndsTheLinkPostsNothing`,
  `aSetTheAppEndsReportsNothing`,
  `aHoldEndingAsTheCameraDisconnectsPostsNothingMore`,
  `aLinkLostDuringARepeatSetLeavesTheAlertedEntryAsItWas`).
- **A GATT call that throws after the handshake, a light write's say, ends
  the link, and the next connection backs off.** A read, write or descriptor
  write the Bluetooth service refuses by throwing leaves Android's client
  busy, so every later op on it would fail; the app ends the link on any
  throw rather than tell them apart. That holds after a throw the handshake
  survived too. The app's end is no switch-off, and the next connection sets
  the light on a fresh client
  (`aLightWriteThatThrowsEndsTheLinkAndTheNextOneBacksOff`,
  `aThrowAfterOneTheHandshakeToleratedStillEndsTheLink`,
  `aSwitchOffStatusAfterAThrowEndedTheLinkIsNoSwitchOff`,
  `aLinkEndedByItsScopeIsNoSwitchOff`). A handshake that fails after a call
  threw backs off too (`aHandshakeWhoseGattCallThrowsBacksOff`); one that
  completes keeps its link (`aThrowTheHandshakeToleratesLeavesTheLinkUp`).
  The radar's link stays up after such a throw
  (`RadarLinkConnectingTest.aSubscribeThatThrowsLeavesTheRadarStreaming`).
- **The alert waits for the audio as the tail light's does**
  ([`RADAR_LINK.md`](RADAR_LINK.md) has the rule; `lightFailToneQuiet` in
  `LightFailAudio.kt` is the hold both share). With no cue sounding, no pause
  and no call, the notification is posted once without a silent marking and
  the tone plays (`aFailureWithNothingInTheWayIsPostedOnceAndSoundsOnce`).
  Otherwise it is posted marked silent at once, then again in the same slot
  with the tone once nothing holds
  (`aHeldFailureIsPostedSilentlyThenAgainWithItsTone`,
  `theFailToneWaitsForAResume`, `theFailToneWaitsForAPauseToRunOut`,
  `theFailToneWaitsForACallToEnd`). A link that ends during the wait, or a
  press, leaves the silent post only
  (`aHeldFailToneNeverSoundsOnceTheLinkEnds`,
  `aPressDuringTheHoldLeavesTheSilentPostOnly`). A released beeper never
  reads quiet, so a report waiting on it, or made after it, leaves the silent
  post only (`aHeldFailToneNeverSoundsOnceTheBeeperIsReleased`,
  `aFailureReportedAfterTheBeeperIsReleasedSoundsNothing`). A cancel during
  the tone ends its caller too, so nothing after the tone runs for a link
  that has ended (`LightFailAudioTest.aCancelDuringTheToneEndsTheCallerToo`).
- **The alert goes out once per fault per ride.** After it, any failure in the
  same ride is posted silent at once, with no tone and no wait for the audio,
  until a light write lands, a new ride starts or a different camera is linked
  (`theNextCamerasFailureAlertsInFull`,
  `aRepeatFailureOnALaterConnectionOnlyUpdatesTheEntry`,
  `aRepeatFailureWhileACueSoundsIsPostedAtOnceAndNeverAgain`,
  `aSwitchTheCameraRefusesOnlyUpdatesTheEntry`). A write that lands takes
  the notification out of the shade and lets the next failure alert
  (`aLandedSetTakesTheFailureOffTheShade`,
  `aFailureAfterALandedSetAlertsAgain`). A write that lands after a failure
  ends its report: no alerting post or tone follows, including when it
  lands while the report still waits for the cue flow's first value
  (`aSwitchThatLandsDuringTheHoldStandsTheHeldReportDown`,
  `aWriteThatLandsWhileTheCueFlowIsStartingLeavesNoPost`); no test lands one
  during the proof read or with nothing holding the tone. A ride is the
  app's own: the camera's link coming back after being off for at least 30
  minutes (`RideSummaryNotificationDecider.NEW_RIDE_GAP_MS`) starts a new one,
  whatever the rider's parked time. The gap is read on the camera's own
  off-time, so it holds with no radar, as in the harness
  (`aFailureOnANewRideAlertsInFullAgain`,
  `aFailureAMinuteShortOfTheNewRideGapOnlyUpdatesTheEntry`,
  `theNewRideGapIsNotTheRidersParkedTime`).
- **The notification's text is about the light, not the connection, and
  expands to both sentences (pinned in English and Spanish).** It is posted only on a link
  that has answered, and it names the mode the failed set was writing, a
  switch's included
  (`ServiceNotificationsTest.theDashcamLightFailureSaysToLookAtTheLightAndShowsInFull`,
  `ServiceNotificationsTest.theDashcamLightFailureSaysToLookAtTheLightAndShowsInFullInSpanishToo`,
  `CameraLightLinkControllerHarnessTest.aSwitchTheCameraRefusesOnlyUpdatesTheEntry`).
  The silent marking is the support library's, and the alerting repost
  replaces it in the same slot
  (`ServiceNotificationsTest.theDashcamLightFailureIsPostedSilentThenAlertingInPlace`).
  Its id is its own, so a cancel takes it out alone and leaves the tail
  light's
  (`ServiceNotificationsTest.theDashcamLightFailureIsCancelledAloneLeavingTheTailLights`).
- **A service that stops takes an entry already posted out of the shade**
  (`DashcamLightFailureServiceTest.theDashcamLightFailureDoesNotOutliveTheService`).
  The link waits on the cue flow of the ride's own beeper, since a flow from
  anywhere else would sound the alert over a cue
  (`DashcamLightFailureServiceTest.theDashcamLinkWaitsOnTheCuesOfTheRidesBeeper`).
