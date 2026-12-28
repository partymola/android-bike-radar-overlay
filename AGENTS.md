# AGENTS.md

Pointer doc for agent-style tools working in this repo. Public-safe.

## Quick start

```bash
docker build -t bike-radar-builder .

# Faster workflow: spin up a persistent build container once per session
# so the Gradle daemon (and Kotlin daemon) stays warm across invocations.
# Warm gradle runs drop from ~2 s to ~0.4 s.
scripts/dev up
scripts/dev gradle :app:testDebugUnitTest --console=plain   # unit tests
scripts/dev gradle :app:assembleDebug --console=plain       # full APK
scripts/dev gradle :app:verifyRoborazziDebug --console=plain
scripts/dev down                                            # when finished

# If `docker run` fails before Gradle starts, the docker bridge cannot create
# veth pairs on this host: export DEV_DOCKER_NETWORK=host.

# Or the one-shot pattern (no daemon, slower; safe to use without `dev up`):
mkdir -p "$HOME/.cache/bike-radar-gradle" "$HOME/.cache/bike-radar-m2"
docker run --rm -v "$PWD:/workspace" -u "$(id -u):$(id -g)" \
  -v "$HOME/.cache/bike-radar-gradle:/gradle-cache" \
  -e GRADLE_USER_HOME=/gradle-cache \
  -v "$HOME/.cache/bike-radar-m2:/m2" \
  -e JAVA_TOOL_OPTIONS=-Dmaven.repo.local=/m2 \
  --tmpfs /tmp:size=2g,exec,mode=1777 \
  -w /workspace bike-radar-builder \
  ./gradlew :app:testDebugUnitTest --console=plain --no-daemon

# `scripts/dev gradle ...` auto-falls back to the one-shot pattern when
# the persistent container is not up, so it is safe to use either way.

adb install -r app/build/outputs/apk/debug/app-debug.apk
```

**Every build runs the wrapper, and `gradle/wrapper/gradle-wrapper.properties`
is the only place a Gradle version is written down.** The container ships a
JDK and no Gradle, and no workflow passes `gradle-version:` to
`gradle/actions/*`, so those actions use the wrapper. Do not reintroduce a
pin to "be explicit": nothing checks a second copy agrees, and a from-source
build (the F-Droid path) could compile with a Gradle no gate had run.

The distribution is not baked into the image, so the first `./gradlew`
against a cold `~/.cache/bike-radar-gradle` downloads it and needs network.
The same goes for Robolectric's SDK jars, cached separately in
`~/.cache/bike-radar-m2`: the first unit-test run on a cold cache downloads
them.

Screenshot tests: `:app:verifyRoborazziDebug` renders the Compose and
Canvas goldens via Robolectric Native Graphics, so they run inside
`testDebugUnitTest` and in CI - no device, emulator, or layoutlib.
Regenerate goldens with `:app:recordRoborazziDebug` and commit the PNGs
under `app/src/test/snapshots/images/`.

**A golden cannot see a system-bar inset.** Robolectric renders no status or
navigation bar, so a screen missing `systemBarsPadding()` produces a byte-identical
golden to one that has it, and every gate stays green while the title sits under
the phone's clock. Every full-screen surface here carries
`Modifier.fillMaxSize().background(br.bg).systemBarsPadding()` on its outermost
container: a `Box` on most, a `Column` on `SoundDemoScreen`,
`AlertVolumeScreen` and the riding-aid notice's gate form, which pins a footer
button below the scrolling text. `OnboardingScreen` is the exception: its
outermost `Box` only guards taps, and the `Column` inside it, around the
progress bar and the steps, carries the modifier. The `Onboarding*Step` files
render inside that `Column`, which is why they carry none of their own. A new
surface that does not is only catchable on a device.

**Before bumping the version, writing a CHANGELOG section or cutting a `v*`
tag, read [`RELEASING.md`](RELEASING.md).** It holds the heading order,
the single-line-bullet rule the release body depends on, the fastlane
changelogs, and the rule that a released section is never revised.

**The store and README screenshots are Roborazzi goldens, copied.** EVERY image
under `screenshots/` and `fastlane/.../phoneScreenshots/` is a byte copy of a
golden from `app/src/test/snapshots/images/`, which is why they carry the
fixture host `homeassistant.local:8123`, a masked token and no device names.
Most are whole screens at 1344x2991. The exception is the overlay strip alone
at 390x2991, `RadarOverlayViewTest.multipleVehicles`, the one published image
that is not a whole screen: it is the README hero and store slot 2 in both
locales. Overlay goldens render the landscape strip a mounted phone shows,
the wide one 390x1185, the narrow one 240x1185 and a range-only radar's
narrow one 144x1185, unless the test asks for portrait; with gesture
navigation the strip ends above the bar, about 24 dp shorter (a bottom
3-button bar takes more). Of those goldens only `multipleVehicles` is
published.
Store slot 1 is the home screen, so do not re-copy the strip into it.

**Re-copy rather than re-capture.** No published image is a device capture: a
capture is 1344x2992, one pixel taller, and would carry the rider's real Home
Assistant host and device names into a public artefact.

`scripts/check-screenshot-freshness.py` reports any portrait image that is no
longer a copy of a current golden. It is a **non-blocking** `ci.yml` step,
because the goldens re-record on any UI change; read the log, not the exit
status. A non-zero "landscape skipped" count means a device capture has come
back, which is what its landscape branch is kept for. It cannot tell whether a
slot holds the RIGHT golden, only that it holds one; the README alt text says
which screen belongs where, so check re-copies by eye.

**Build-dir permission gotcha:** if `:app:testDebugUnitTest` fails with
`Unable to delete directory .../test-results/...`, a previous container left
root-owned files. Clean with:

```bash
docker run --rm -v "$PWD:/workspace" -w /workspace bike-radar-builder \
  rm -rf /workspace/app/build
```

## Architecture

For a narrative map of the whole system (service shell, coordinators, state
buses, the overlay/alert pipeline, the pure decider core, and the BLE lifecycle),
see [`ARCHITECTURE.md`](ARCHITECTURE.md), whose Key files table maps each part
to its file. The notes below are the working summary.

- Single foreground service (`BikeRadarService`), Compose-only UI, no
  fragments. The two BLE links now live in their own coordinators -
  `RadarLinkController` (rear radar) and `CameraLightLinkController` (front
  camera/light); the one-shot battery reads live in `BatteryReader`, and the
  scan and its dispatch in `DeviceStarter` (`scheduleRead` routes a sighting
  to the radar link / camera link / battery read). What remains in the
  service is the coordinator hub: the wiring, the intent dispatch and the
  foreground-service lifecycle. Behaviour is split across
  single-responsibility coordinators injected at `onCreate` (overlay pipeline,
  radar link, camera-light link, radar-link/walk-away state machine, battery
  reader, HA publishing, notifications, capture log, known-device cache - see
  Key files in ARCHITECTURE.md). The service stays the sole owner of `scope`
  and the warm `AlertBeeper`; `RadarLinkCoordinator` owns the
  radar-link/walk-away state (`_radarLinkState`) and the transitions that
  drive the dismount alarm + the dropped-radar cue. The radar controller
  reaches the state through a `RadarLinkStateGateway`, and the camera
  controller reads the radar off-time through an injected lambda for its
  shared backoff cap. The camera controller reports each completed
  handshake, each link the camera itself ends after one, each connection's
  end and its loop's end to the coordinator through `DashcamLinkGateway`.
  That is what lets the dashcam walk-away alarm count a switched-off camera
  as off at once and a camera with its link up as heard, and only while the
  camera link runs, which needs the Dashcam light's auto-switch on
  (`CameraLightLinkControllerHarnessTest`, `DashcamSwitchOffServiceTest`,
  `DashcamLinkHeardTest`).
- **The riding-aid notice is in front of every other destination, and it
  gates activities, never the service.** Before changing `startDestination`,
  `MainActivity`'s routing or `RadarConsentActivity`, read "The riding-aid
  notice" in [`ARCHITECTURE.md`](ARCHITECTURE.md).
- **`MainActivity`'s graph takes a touch only once its screen has settled.**
  `settledTapsOnly` drops one while a screen fades in or out. It also drops
  one for the double-tap timeout after the screen changes, and after the
  window gains focus, at launch too. Without it, the second tap of a double
  tap leaves two screens, acts on the next one (`LeaveOnceDoubleTapTest`), or
  acts on the screen a closing dialog uncovers
  (`ScreenRegainsFocusDoubleTapTest`). Setup keeps its own guard, which does
  more: it drops a tap within the double-tap timeout of the last tap, the
  first tap while the window is unfocused, and every tap while a step slides.
  A dialog is a window outside `settledTapsOnly`: every one goes through
  `SettledAlertDialog` (`DialogDoubleTapTest`, `SettledAlertDialogOnlyTest`).
- The app connects to two BLE device classes: the rear radar and the front
  camera/light. Each has its own AMV UUID pair (see Gotchas).
- HA integration is optional; the overlay works standalone.
- Front-light mode is auto-set on every BLE connect: the rider's day mode
  before sunset and night mode after (defaults Day flash and Low), using
  `SunsetCalculator` driven by `RideLocationResolver`: rider-entered manual
  coordinates if set, else `LocationCache`'s approximate area, else a London
  fallback. A one-shot dawn/dusk flip is scheduled for the rest of the
  session. Skipped when `cameraLightUserOverride` is set (manual side-button
  press during the session). See `CameraLightLinkController.kt` connect path.
  Where the location comes from, and why the service cannot read it itself:
  "Location for light auto-mode" in `ARCHITECTURE.md`.
- Capture log is opt-in (off by default; `Prefs.captureLoggingEnabled`, toggled
  on the Debug screen). When enabled it is written to
  `/sdcard/Android/data/es.jjrh.bikeradar/files/captures/bike-radar-capture-<stamp>.log`
  (the `captures/` subdir scopes the FileProvider share to the logs, not the
  whole external-files root). Cap is `MAX_CAPTURE_LOGS = 50`; with the toggle
  off no file is created.
  `clog` lines mirror to logcat only in debug builds (`BuildConfig.DEBUG`);
  release builds keep BLE/movement payloads out of logcat. Every other sink
  carrying raw device bytes is guarded the same way, because the handshake
  replies include the device-ID frame. `SettingsPrivacyLogcatGuardTest` names
  and pins those sites; no runtime test can, since `BuildConfig.DEBUG` is true
  under the test variant. The boundary is RAW BYTES: a decoded value the app
  already publishes to Home Assistant is not a payload, though some are
  guarded and pinned anyway because they sit beside one. Device names and
  connection state still reach release logcat, deliberately: reading it takes
  a developer tool, and no report template asks for it.
  How files open and close, "Record connection setup", the stored link probe
  and the build stamp: "Capture log files" in `ARCHITECTURE.md`.
- **In the journal and crash reports, words with four or more digits are
  masked.** That is where some devices put a serial in their name.
  `LogRedaction.shareable` applies the rule and removes addresses.
  `LinkEventJournal` uses it on write and on read, and `CrashLogger` in each
  report (`LinkEventJournalTest`, `CrashLoggerTest`). A one-time pass at app
  start covers files already on disk and retries until it succeeds
  (`StoredFilesMaskTest`). A long number survives only in these shapes, so give a
  new journal line's number one of them: a `key=` that is lowercase with no
  digits, `ms` or ` s`, a date, or `0x` (`DiagnosticBundleTest`). A capture log
  takes no device name (`RadarLinkCaptureLogTest.aCaptureLogNeverCarriesTheRadarsName`); the serial in a
  setup transcript is there on purpose, and the rider is told before sharing it.

## Protocol reference

Authoritative spec: https://github.com/partymola/bike-radar-docs/blob/main/PROTOCOL.md
(sibling repo). Clone it next to this repo for local reference; reference
decoders in both Python and Kotlin live there.

## Naming rules for contributors

- No "Varia", "Garmin", "RearVue", "Vue" in class, package, or file names.
- Vendor names ALLOWED in `bike-radar-docs/PROTOCOL.md`, KDoc block comments,
  prior-art credits, and device-name-matching heuristics (the radar
  advertises its local name as "RearVue8", so our matchers have to look
  for it literally).
- Test fixtures name the radar and the front camera with made-up names
  ("Tail Unit 8"), never a product name. A fixture only has to look like a
  device, and a product name dates. The exception is a name the app has to
  recognise: a test of `DeviceNameMatcher`, a device that must pass it to
  reach the code under test, or one it must recognise in order to refuse,
  such as a front camera sharing the radar's vendor word. A made-up name is
  refused by any matcher, so a "refused" test on one checks nothing.
- MQTT topics and unique ids are namespaced under `HaClient.NS`
  (`bikeradar`). Current Home Assistant builds a new install's entity ids
  from the device name, `Bike Radar <device>` (`HaClient.deviceJson`), and
  an existing install keeps the ids it has. `NS` was a vendor name until
  the same namespace also carried the front camera and the ride statistics.
  Renaming it again breaks every rider's automations, so if it ever changes,
  add the old value to `cleanupStaleDiscoveryTopics` to retire the entities
  it created.
- `BikeRadarService.slug()` strips `varia_` from a device's ADVERTISED name
  and is unrelated to that namespace. Leave it alone.

## Writing copy (UI strings)

**Before adding or editing any user-facing string, in any locale, read
[`WRITING_COPY.md`](WRITING_COPY.md)**. It holds the Spain-Spanish rules
(never "rodar"; the percent sign takes no space), the Privacy screen
exception, and what `scripts/privacy-disclosure-check.sh` checks in English,
Spanish and Polish. The script cannot see a paragraph that
keeps its tokens while saying less in one locale, so when a disclosure changes
every locale is read side by side.

## Testing

- Tests hard-code literal expected values. Never assert a production constant
  against itself (`assertEquals(SOME_CONSTANT, actual)` stays green when the
  constant is wrong - a *tautological test*; see "DAMP vs DRY" and "don't share
  constants between test and production"). Mutation testing is the detector: if
  unsure a test pins a value, change the constant to a plausible wrong one (25
  to 90, not to 0) and confirm a test goes red.
- **A consequence: never conclude "nothing pins this" from grepping for the
  constant.** The tests that pin one hardest deliberately do not name it, and
  a hit the grep does return can be a test that derives its instants from the
  constant, so stays green whatever the value becomes. Grep
  `RADAR_DROP_ACTIVITY_FRESH_MS` and no test names it. The one holding that
  window apart from the rider's configurable one is
  `theSpeedGateKeepsItsOwnWindowWhateverTheRiderChooses`, on a literal
  `9_999L`. Read the test file, or search for the behaviour, not the symbol.
- **Before adding a test, find the one that would already fail, and extend or
  replace it.** A test that overtakes a weaker one removes it in the same
  commit. Test every case of a rule where the rule lives, and give each caller
  one test that proves the wiring.
- A test that asserts something does not happen also shows the smallest change
  that makes it happen. Otherwise it passes with the feature missing.
- **Before removing a test, compare its set-up and its path with the
  survivor's, not only the rule.** A setting, a kind of radar or a reconnect
  that only it takes is a check lost. See the survivor fail for the smallest
  change the removed test would have caught.
- Assert a translation only for grammar, safety or privacy.
- All decoder logic is pure JVM; test with `:app:testDebugUnitTest`
  (Robolectric). CI runs this alongside `:app:lintDebug`,
  `:app:ktlintCheck`, `:app:verifyRoborazziDebug`, and
  `:app:jacocoCoverageVerification` (see
  [`QUALITY_GATES.md`](QUALITY_GATES.md)).
- Roborazzi screenshot tests render via Robolectric Native Graphics and run
  as part of `testDebugUnitTest`. `:app:verifyRoborazziDebug` compares
  against the golden PNGs.
- To regenerate goldens: `:app:recordRoborazziDebug`. Commit the updated
  PNGs under `app/src/test/snapshots/images/`.
- Writing a new screenshot test: Compose screens use
  `captureRoboImage { MyComposable() }` (lambda form, no compose rule). A
  detached custom `View` can't use `View.captureRoboImage()` - it needs an
  Activity and fails with "View should have Activity"; instead measure + lay
  out the view, draw it to a `Bitmap`, and capture that (see
  `RadarOverlayViewTest`).
- **Corpus-replay gate** (`CorpusReplayGate`): replays a private ride-capture
  corpus through the real decoder + decider and compares per-capture alert
  tallies against a baseline stored alongside the corpus. Run before pushing
  any alert-behaviour change:
  `scripts/dev gradle :app:testDebugUnitTest --rerun --tests es.jjrh.bikeradar.CorpusReplayGate
  -Pbikeradar.corpusDir=/workspace/<your capture directory>`. Without
  `--rerun`, Gradle does not see that a ride changed and can replay nothing.
  Without the property the test assume-skips (CI and corpus-less checkouts are
  unaffected). On an intentional change, re-record with
  `-Pbikeradar.corpusRecord=true` and cite the failure diff as the
  before/after evidence in review, without the ride names, which hold dates
  and times. Add `--no-configuration-cache` to corpus
  runs: the property is captured into the configuration cache, so a cached
  entry can leak a previous run's corpus path into an invocation that omitted
  the flag. `-Pbikeradar.corpusUnconfidentWait=true` replays with the
  Experimental unconfident wait on; it is compare-only, and its diff is what
  the wait changes. Check that the result line says the wait was on.
  `-Pbikeradar.corpusMirror=true` replays every ride mirrored left to right,
  also compare-only: a clean run means each ride's cue counts are unchanged
  when mirrored (the decoder's own gates still see the ride unmirrored). Its
  result line says "mirrored".
  - **The path must be the one Gradle sees, not the one your shell sees.**
    Gradle runs inside the build container with the repo mounted at
    `/workspace`, so a host path resolves to nothing there. A missing
    directory is indistinguishable from an absent property: the test
    assume-skips and the build reports SUCCESS, so a corpus run that checked
    nothing looks exactly like one that passed.
  - **Confirm it ran rather than trusting the exit code.** Check
    `skipped="0"` in
    `app/build/test-results/testDebugUnitTest/TEST-es.jjrh.bikeradar.CorpusReplayGate.xml`,
    or compare the case time: a real replay takes seconds, a skip takes
    milliseconds.
  - A capture with no baseline entry is not compared, so dropping new rides
    into the corpus does not extend coverage until the baseline is
    re-recorded. Count the baseline entries against the corpus before reading
    a pass as "the new rides are clean".
- **Cue-ledger gate** (`CueLedgerReplayTest`): the in-repo, CI-run companion
  to the corpus gate. Replays the committed `replay-fixture.txt` through the
  real decoder -> decider -> cue and asserts the *ordered* cue ledger against
  a baked golden, so a change to the beep, all-clear and urgent paths
  surfaces as a reviewable diff with no private corpus. Regenerate after an
  intentional change with `-Pbikeradar.cueLedgerRecord=true
  --no-configuration-cache` and paste the printed ledgers into the test's
  `DEFAULT_GOLDEN` and `ALONG_AXIS_GOLDEN`; cite the diff in review.
  - **It reaches each urgent path, the stationary one in two windows, and
    that is all it can show.** The
    fixture holds one stopped rider with fast closers, one slow rider with a
    fast closer and one stopped rider with a car that closes then slows, on
    radar-only wiring with no eBike data at a 20 m alert distance.
    `lowSpeedUrgentOffSilencesOnlyTheSlowRidersUrgent`,
    `unconfidentWaitOnWithholdsOnlyTheSlowingCarsUrgent`,
    `theNarrowestPassClearanceMovesOnlyTheUrgents` and
    `theWidestPassClearanceMovesOnlyTheUrgents` pin what each setting does
    to those windows, so a change that stops a setting reaching its urgents
    fails CI. A green run is still no cover for a change to an urgent
    threshold, the unconfident wait, or the moving path at other rider
    speeds: only the private `CorpusReplayGate` corpus can judge those.
  - `RadarV1ReplayTest` is the range-only stream's ledger, over
    `replay-fixture-v1.txt`; the same `-Pbikeradar.cueLedgerRecord` flag
    prints its `V1_GOLDEN` and `EBIKE_STOPPED_GOLDEN`.
- No Android instrumentation tests (`connectedDebugAndroidTest`) in this repo.
- Decoder tests build a 9-byte target struct via the `target()` helper;
  `templateLocked = true` by default so new tests appear in snapshots.

## Static analysis & coverage

CI runs ktlint, lint, JaCoCo (a project ratchet plus a diff-coverage gate),
a release DEX keep gate, `boot-smoke`, licence-header, transitive-licence and
privacy-disclosure checks, and CodeQL. **Before changing a workflow under
`.github/`, `.editorconfig`, the coverage, lint or R8 configuration,
`proguard-rules.pro`, or a gate script, read
[`QUALITY_GATES.md`](QUALITY_GATES.md)**: what each gate checks and what
must not be changed about it. Five that bite in ordinary work:

- A Kotlin compiler warning fails the build, in every variant.
- ktlint's baseline is empty and all code must be clean; `:app:ktlintFormat`
  fixes most findings. Never regenerate the baseline to silence one.
- Run `:app:jacocoDiffReport` immediately before
  `scripts/diff-coverage-gate.py`: the script reads that report and never
  builds it, and a stale one looks like a real measurement.
- A new enum whose constant NAMES are persisted or published, or a new
  constant in an enum already listed (the light modes, `AttentionKind` and
  others), goes into the DEX keep table in
  `scripts/check-release-dex-keeps.py` by hand; nothing forces it in.
- Every new Kotlin, AIDL, first-party Python or shell file carries an SPDX
  identifier and a copyright line (`GPL-3.0-or-later`; `Apache-2.0` on the six
  contract files), and every GPL one the `Additional terms (GPLv3 section 7)`
  line. CI blocks on it; check with
  `python3 scripts/check-licence-headers.py`, and `--fix` inserts what is
  missing.

## Gotchas

- `CameraLightMode`'s BLE wire value is `ordinal + 1`, so reordering its
  constants breaks the device protocol. The release DEX gate cannot see it,
  since it reads names, not order; `CameraLightModeWireFormatTest` pins the
  bytes.
- **`RadarLightMode`'s ORDER is not a wire format, and must not become one.**
  The wire values are `RadarContract.LIGHT_MODE_*`, and `RadarIpcBinder` maps
  them to the enum case by case, so the two move independently. Do NOT
  refactor that `when` toward `RadarLightMode.entries.getOrNull(mode)`: an
  ordinal makes reordering the constants change what every already-installed
  consumer sets on a rider's tail light, with no compile error, no failing
  test, the DEX gate blind to it because it reads names, and the consumer a
  different APK.
  `RadarIpcBinderTest.theWireValueOfEveryLightModeIsFixed` maps each
  constant to a literal int and
  `anOutOfRangeLightModeIsRefusedRatherThanCoerced` pins the boundary;
  `RadarContractTest.everyLightModeWireValueIsFixedAndDistinct` pins the
  constants themselves. Do not restate any of them as
  `RadarLightMode.X.ordinal`, which is what would make them agree with the
  code by construction and stop failing. Changing a `LIGHT_MODE_*` value is a
  `RadarContract.VERSION` bump; a new mode needs a value and a `when` branch,
  and until it has both it is simply unsettable over the contract.
- After `adb install -r` the radar GATT may be left half-open;
  `runRadarConnection`'s ABORT path closes and reconnects automatically
  (~1.5 s). If the reconnect doesn't happen, see live-testing recovery
  below.
- **Before changing the radar link (`RadarLinkController`,
  `RadarLinkCoordinator`, `RadarSelection`, `DeviceStarter`'s scan
  dispatch, cache replay and `startRadarIfIdle`) or the tail light's
  auto-mode and failure notification (`RadarTailLight`), read
  [`RADAR_LINK.md`](RADAR_LINK.md).** It holds what the link must not do and
  the test that pins each: how a pinned radar is chosen, the bound on
  service discovery (`ServiceDiscovery` in `BleConnect.kt`, shared with the
  front camera and the eBike reader), when the radar counts as up, the
  connect-time writes beside the decode loop and the tail-light failure
  report. One rule from it applies everywhere: never subscribe the CCCD of
  `6a4e3203` on a radar that has `6a4e3204`.
- **Before changing the front camera's link (`CameraLightLinkController`),
  `DashcamProbe`, `BatteryReader` or the dashcam walk-away alarm's probe, or
  the dashcam light's set and failure report, read
  [`CAMERA_LINK.md`](CAMERA_LINK.md).** The alarm hears the camera only
  through a battery read it answered or its established light link, never
  through `BatteryStateBus`.
- **No connection loop waits on Home Assistant.** Battery readings, the
  front-light mode and the eBike's lock state and drive battery are handed to
  `HaPublisher` and sent off the loop; an awaited send holds the radar frames.
  The tests that pin it: "Home Assistant is optional" in `ARCHITECTURE.md`.
- AMV UUID pairs differ by device class: the rear radar uses RX=`6a4e2811`/
  TX=`6a4e2821`; the front camera/light uses RX=`6a4e2810`/TX=`6a4e2820`.
  Mixing the pairs causes silent handshake failure — the device accepts the
  writes but never responds correctly. `DeviceVariant` selects the right
  pair (`RADAR` or `FRONT_CAMERA`).
- Pairing: Android 16 / Pixel's programmatic `createBond()` is broken for
  LESC; the app never calls it. User must pair once via system Settings.
- eBike data is READ-ONLY: `EBikeStatusReader` is a GATT client that connects
  out to the bonded eBike and subscribes to the proprietary status-notify char
  Bosch Flow already streams (it fans out to every subscriber). It works only
  while Flow holds the link, and never writes the bike's command channel.
  `findBondedEBikeMac` picks the eBike from the bonded-device list by name.
- The `<queries>` entry for `com.bosch.ebike.onebikeapp` is load-bearing:
  without it `getLaunchIntentForPackage` returns null on Android 11+ and
  "Open Flow" silently falls back to the Play Store.
- **Settings cannot ask Android about an app the rider granted.** There is no
  `<queries>` entry for consumer apps, so on Android 11+ the package manager
  sees one only after it has bound or opened the consent screen, and, measured
  on an emulator, loses it again after a reboot. The gate and the consent
  decider run while that app is calling, so their lookups work; a lookup from
  Settings answers as if the app were not installed. That is why the outcome
  of each key check that could read the app's keys is RECORDED as
  `RadarGrant.refused` at that moment rather than derived by Settings
  (`StoredRadarAccessGateTest`, `RadarConsentDeciderTest`,
  `SettingsRadarAccessRefusedTest`).
  The unit suite drives both through fake identities, so it cannot see this;
  check a change here on a device or emulator.
- To test Onboarding without destroying your production install's pairing
  state, build the `onbtest` buildType
  (`scripts/dev gradle :app:assembleOnbtest`). It installs side-by-side under
  `es.jjrh.bikeradar.onbtest` with its own SharedPreferences. Uninstall when
  done: `adb uninstall es.jjrh.bikeradar.onbtest`.
- No build type carries Home Assistant credentials: the rider enters them, and
  a debug install keeps them across `adb install -r`. A `local.properties`
  value compiled into `BuildConfig` would sit in every APK of that build type
  and its build output (`HaCredentialsTest.noBuildCarriesHomeAssistantCredentials`).
- Live-testing via ADB: `am stopservice .../BikeRadarService` BEFORE
  `adb install -r` lets `onDestroy` clear the radar GATT cleanly. Post-
  install, `am force-stop` + `monkey ... LAUNCHER 1` for a clean relaunch.
  If Bluedroid stays stuck, `svc bluetooth disable && svc bluetooth enable`
  resets it. Wait for `BikeRadar.Radar: handshake complete` + `first V2
  frame` in logcat before declaring the app ready to test.
- AlertDecider's imminent-impact override has ONE kinematic gate, TTC
  (`TTC <= 3 s AND closing >= 6 m/s AND distance <= alertMaxM`). It arms
  when the rider is stationary, and - via the low-speed extension
  (`urgentLowSpeedEnabled`, default on) - while moving at <= 15 km/h with
  the closing floor raised to 10 m/s on that moving path. That one gate
  covers the whole near third at the floor speed on both paths at every
  alert distance the slider offers, and `Prefs.alertMaxDistanceM` clamps
  to that 10-40 m range (`AlertDeciderTest`, "a near-third car at the
  floor closing speed fires the urgent at every slider distance";
  `PrefsTest`). Boundary tests in `AlertDeciderTest.kt` pin the rest.
  Don't shorten the TTC window, move either closing floor or widen the
  slider without re-running the capture replay.
- `AlertBeeper` is service-scoped (allocated in `BikeRadarService.onCreate`,
  released in `onDestroy`); do not allocate one per connection. Before
  changing it, `WalkAwayAlarm` or any second beeper, read "Implementation
  notes" in [`AUDIO_DESIGN.md`](AUDIO_DESIGN.md): the shared alarm-volume
  slot, the walk-away interlock and its lock, and the focus timer.
- While a call is active (`audioManager.mode` is `MODE_IN_CALL` for telephony
  or `MODE_IN_COMMUNICATION` for VoIP) the close-pass beeper skips the audio
  path entirely (visual overlay still fires). Non-negotiable, no Settings
  toggle. The overlay is also shown over a granted app's hold for the length
  of the call, since it is then the only warning the app can give, and the
  hold applies again after (`aCallPutsAHeldOverlayBackAndTheHoldResumesAfter`).
  The ride notification drops its "Overlay hidden" line for the call, and
  `ServiceNotifications.launchReposts` reposts it whenever the holders or the
  call state change (`aCallStartingOrEndingRepostsTheLine`).
  `AlertBeeper.isCallMode` is the one definition of "a call"
  (`AlertBeeperCallModeTest`); `suppressForCall` reads it.
- `ACCESS_COARSE_LOCATION` is optional and IS prompted in-app: in onboarding,
  in Settings -> Permissions, and via a contextual card in Settings -> Light
  auto-mode (shown while a light the app switches has its auto-mode on: an
  owned dashcam's, or the tail light of a radar that is not distance-only -
  granted or not, because the card also carries the manual-coordinate
  override). All three
  surfaces offer manual coordinate entry as an alternative to the grant,
  sharing one integrated "grant or enter coordinates" component. A screen that
  builds the alternative itself does so ONLY via `locationAlternativeFor()` in
  `ManualLocation.kt`, which binds it to the shared `ManualLocationState`; a
  screen that delegates to a stateless leaf passes that state's summary and
  callbacks down, and the leaf calls `locationAlternative()`. Never hand-build a
  `PermissionAlternative` on a production screen: the card then promises
  coordinate entry the screen does not wire up, and nothing compiled catches it.
  **The Roborazzi goldens cannot pin this** - the permissions and lights
  ones share their screen's layout but inject their own alternative into its
  card slot. The three
  `*CoordinatesTest` classes compose the real screens and are what fails; each
  pins that save reaches `Prefs` and the card, that clear empties both, and that
  the dialog opens and closes. If location is neither granted nor set, the
  day/night auto-mode falls back to London times.

## Audio design

The alert-audio model - close-pass tier beeps, the urgent impact cue, the
all-clear chime, the radar drop/reconnect cues, and the inactivation states
(audio-focus ducking + in-call suppression) - is an informal
implementation of the IEC 60601-1-8 alarm-system pattern: distinct alarm
*classes* (by timbre, not fine pitch), alarm parsimony, and an imminent-impact
cue that cuts through the managed beep channel and its own episode pacing when
a new condition appears. No in-ride cue overrides a rider's pause (`AUDIO_DESIGN.md`,
"When the audio steps back"). Design inspiration only; the app is not a medical
device and makes no compliance claim. The authoritative description of each
cue and its rationale lives in the `AlertBeeper.kt` / `AlertDecider.kt` KDoc,
which is kept current with the code - this note is the conceptual frame, not
a behaviour spec to keep in sync.

## Contributing

- GPL-3.0-or-later. Don't copy non-GPL-compatible code.
- **Two files carry the cross-app licensing, and they cover different halves.**
  Change either only on purpose.
  Which six files are Apache-2.0, what `additional-permission.txt` grants,
  the import rule and the three places the file list lives:
  [`LICENSING_NOTES.md`](LICENSING_NOTES.md). Read it before touching a
  contract file, a licence header or the README's licence section.
  **A new field on `RadarStateParcel` is a disclosure change**: update
  `settings_privacy_to_apps_body` in every locale in the same commit; no
  check forces it. On the MQTT side a new key inside an existing payload is
  not caught by any test either, and is disclosed by hand. The discovery
  device block, the close-pass event and the `ride_final` event are the
  exceptions: `theDeviceBlockCarriesOnlyTheFieldsItDiscloses`,
  `theClosePassEventCarriesOnlyTheFieldsItDiscloses` and
  `HaClientRideFinalTest.theEventCarriesOnlyTheFieldsItDiscloses` pin their
  keys.
  `eachLocalesClosePassBulletNamesEveryKeyOfTheEvent` and the privacy check
  pin the close-pass bullet's fields.
- **A comment keeps the fact a maintainer could undo, and the test that pins
  it. Everything else goes.** Cut the argument for the fact, the second example,
  the consequence restated, and any sentence whose job is to show that the
  reasoning happened. This is a public repo, so volume is exposure as well as
  noise; the exception is the files a consumer copies, where the KDoc is the API
  documentation they read.
  **Cutting has its own failure mode, and it is worse than verbosity: keeping a
  claim while deleting what enforces it.** Before deleting a sentence, ask
  whether anything else in the repo still says it. Two here are load-bearing
  and easy to mistake for padding: `RadarControlBridge`'s "no two connection
  attempts overlap", whose enforcing properties live in
  `RadarLinkController`, and `onConsumerDied`'s lock-ordering argument, which
  rests on AOSP behaviour no test here drives. An external assumption about
  framework behaviour, and any invariant no test drives, both stay whatever
  the length.
- `additional-terms.txt` (GPLv3 section 7(c) and 7(d)) requires a published
  modified build to take another name and application id and not pass as the
  original, and any published build other than an unchanged copy of a release
  not to pass as released by the original author; every GPL header in the
  licence check's scope points at it. See
  [`LICENSING_NOTES.md`](LICENSING_NOTES.md).
- Protocol corrections go to the `bike-radar-docs` repo, not this one.
- Decoder behaviour changes must add or update unit tests.
- Commit subjects use the conventional-commits prefixes already
  visible in `git log`: `feat:`, `fix:`, `ui:`, `test:`, `build:`,
  `ci:`, `docs(...):`, plus area-scoped ones like `ble:`, `ha:`,
  `protocol:`, `service:`, `release:`. Optional scope like
  `ui(onboarding):` or `feat(alerts):`.

## Sibling repository

The sibling docs repo `../bike-radar-docs/` (public) is the canonical
protocol spec.
