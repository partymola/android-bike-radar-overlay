# Radar protocol (app-local summary)

This file documents the subset of the Garmin Varia radar BLE protocol that
**this app** actually depends on. It is a reader's guide for anyone opening
the code and asking "why does it do that?" — not a full protocol
reference.

The authoritative, vendor-neutral spec (with reference decoders in Python
and Kotlin, sample captures, and open questions) lives in the sibling repo:

**<https://github.com/partymola/bike-radar-docs/blob/main/PROTOCOL.md>**

When the two docs disagree, `bike-radar-docs` is canonical and this file is
out of date. Treat `bike-radar-docs` as the source of truth.

## Scope

Covers only what the app wires into:

- Two supported devices: Garmin Varia **RearVue 820** (rear radar + camera)
  and Garmin Varia **Vue** (dashcam: battery and front-light mode).
- Verified on Pixel 10 Pro XL, Android 16.
- The V2 target stream (`6a4e3204`), the AMV 04 handshake that enables
  it, the standard BLE battery service on both devices, and the light-mode
  control on both.

Not covered here (see the canonical spec): the V1 cleartext stream layout,
firmware/DIS dumps, settings service semantics beyond light-mode control,
other Varia models (RTL515/516, Vue 870), Garmin's full command vocabulary.

## UUIDs used

Garmin shorthand: write the first 4 hex digits; the rest of the UUID is
always `-667b-11e3-949a-0800200c9a66`.

| UUID | Role | Direction | CCCD? |
|------|------|-----------|-------|
| `0x180f` / `0x2a19` | Standard battery service / level | READ, NOTIFY | **yes, pre-handshake**; on the range-only fallback, after its read; never on a direct read |
| `6a4e2800` | Config / handshake service | — | — |
| `6a4e2811` | Handshake RX | NOTIFY | **yes, pre-handshake** |
| `6a4e2821` | Handshake TX | WRITE-NO-RESP | no |
| `6a4e2810` | Handshake RX (Vue) | NOTIFY | **yes, pre-handshake** |
| `6a4e2820` | Handshake TX (Vue) | WRITE-NO-RESP | no |
| `6a4e2f00` | Control / settings service | — | — |
| `6a4e2f11` | Settings ACK, light command | INDICATE, WRITE | **yes, pre-handshake** |
| `6a4e2f12` | Settings notify | NOTIFY | post-handshake, debug settings probe only (radar) |
| `6a4e2f14` | Light mode-state | NOTIFY | post-handshake: always on the camera light link; on the radar with tail-light auto-mode or the debug settings probe |
| `6a4e3200` | Radar service | — | — |
| `6a4e3203` | V1 cleartext stream | NOTIFY | **only when `6a4e3204` is absent; see below** |
| `6a4e3204` | V2 target stream | NOTIFY | yes, post-handshake only |

Scan filter: the advert carries the 16-bit Garmin company UUID `0xfe1f`.
The Vue does **not** advertise any `6a4e2xxx` service, so the scan filter
has to match on `0xfe1f` to catch both devices (see `BatteryScanReceiver`).

### Critical: never subscribe the V1 CCCD on a radar that has `6a4e3204`

`6a4e3203` only starts notifying once its CCCD is subscribed - it does not
broadcast regardless - and subscribing it can pin the radar in V1 mode and
suppress the `6a4e3204` stream we rely on (the official app never subscribes
it during a V2 session). The pin outlives the connection: later connections
that never touch the CCCD get no V2 either, until the radar is power-cycled.

The one sanctioned subscribe is the range-only fallback below, and its gate
is that whole hazard: it runs only on a radar whose freshly re-read service
table carries no `6a4e3204` at all, so a radar that has V2 can never reach
it, whatever the handshake does
(`RadarLinkLegacyStreamTest.aV2CapableRadarNeverFallsBackHoweverTheHandshakeEnds`).
The table must be re-read rather than trusted, because Android serves
discovery from a per-device cache; if that cache cannot be cleared, the
fallback is refused rather than risking the pin. See `Uuids.kt` for the
permanent warning and the canonical spec for the firmware behaviour it
guards.

## CCCD subscribe order

Order matters. On every radar connect, `EnablingSequence.runHandshake` runs
steps 1 to 4, then `RadarLinkController.connectAndRun` runs 5 and 6.

**Pre-handshake** (a failed `2811` or `2f11` subscribe aborts the
handshake):

1. `6a4e2811` NOTIFY: handshake reply channel
2. `6a4e2f11` INDICATE: without this, a WRITE_REQ to `2f11` returns error
   `0xFD`
3. `0x2a19` READ, then its CCCD subscribed for NOTIFY. Without this step
   the radar never streams `6a4e3204`, even after a successful handshake.
   A failed read or subscribe does not abort.

**Run the AMV 04 handshake** on `6a4e2821` (TX) / `6a4e2811` (RX). See
below.

**Post-handshake**, still in `runHandshake`:

4. `6a4e3204` NOTIFY: V2 target stream, between the DIS model read and the
   DIS firmware and serial reads. A failed subscribe aborts.

**Connect-time setup**, in `connectAndRun`'s setup job beside the decode
loop, only after `runHandshake` succeeds:

5. `6a4e2f14` NOTIFY, when the tail-light auto-mode or the debug settings
   probe is on
6. `6a4e2f12` CCCD, when the debug settings probe is on

A failure of either subscribe does not abort the link. Each of the two that
is sent goes out before the first tail-light write.

**Never on a radar that has `6a4e3204`:** the `6a4e3203` CCCD. See warning
above.

On the Vue, `runHandshake` runs steps 1 to 3 with `2810` in place of
`2811`, then the AMV open, cmd `04` and enumerate steps, and a three-frame
`0x18` sub-mode toggle, on `2820` / `2810`. There is no device-ID or
capability exchange and no step 4. After it, `CameraLightLinkController`
subscribes `2f14`.

## AMV 04 handshake

The V2 stream is enabled by a fixed exchange on `2821` (TX) and `2811`
(RX). A few prefix bytes (`pfxEnum`, `pfxCmd`, and a lead byte from the
device-ID frame) are echoed from the device's earlier replies, the device-ID
step carries the phone's make and model, and replies are awaited between
writes. Full recipe is in
`EnablingSequence.runHandshake`.

### APK-reinstall self-heal

`adb install -r` SIGKILLs the process without running `onDestroy`, so
Bluedroid retains a half-open GATT reference across the reinstall. The
fresh process reconnects, discovers services fine, but the AMV 04
handshake times out with the log line `# script: ABORT: AMV 04 reply never
arrived`.

A handshake ABORT closes the GATT, and the reconnect loop opens a fresh
one about 1.5 s later without growing its backoff, so it keeps retrying.
There are two exceptions. A radar whose service table carries no
`6a4e3204` takes the range-only fallback below instead, and an abort after
a GATT call threw backs off like any failed attempt
(`RadarLinkConnectingTest.aHandshakeWhoseGattCallThrowsBacksOff`). In the capture log the pair
reads:

```
# script: ABORT: <reason>
# handshake aborted - closing gatt for quick reconnect
```

Those lines only reach a file when the Debug screen's **Record connection
setup** toggle is on. With capture logging on, the file otherwise opens
after a successful handshake, so an attempt that aborts writes nothing.

Without this self-heal a single APK reinstall wedges the connection until
the user toggles Bluetooth.

## V2 target stream (`6a4e3204`)

Packet layout: `[2-byte LE header] + N * [9-byte target struct]`.

Header bits:

| Bit | Meaning |
|-----|---------|
| `0x0001` | Status/ack frame, no target payload. Skip. |
| `0x0004` | Device-status frame: no targets. Only the 6-byte full frame carries the rider's own bike speed, in `payload[5]` (`x0.25` m/s), used for adaptive alerts. Any other length, the 5-byte sparse frame included, leaves the last speed in place. |
| anything else | Decode N target structs from body. |

### 9-byte target struct

| Byte | Type | Field | Notes |
|------|------|-------|-------|
| 0 | u8 | `targetId` | Radar-assigned track ID, stable across frames |
| 1 | u8 | `targetClass` | Signature class; see `CLASS_*` constants in `RadarV2Decoder.kt` |
| 2..4 | - | `rangeY` + `rangeX` | 24-bit little-endian packed pair; see below |
| 5 | u8 | length | Class template, x0.25 m. **Not** a real measurement |
| 6 | u8 | width | Class template, x0.25 m. **Not** a real measurement |
| 7 | i8 | `speedY` | Longitudinal closing speed, x0.5 m/s, negative = approaching |
| 8 | i8 | `speedX` | Lateral velocity, x0.5 m/s; `0x80` = "no lateral velocity" sentinel |

**Range decode.** Bytes [2..4] are a 24-bit little-endian word packing two
signed fields: bits 0..10 = `rangeX` (11-bit signed, x0.1 m) and bits 11..23
= `rangeY` (13-bit signed, x0.1 m, ~220 m in practice). `rangeY > 0` is
behind the rider; `rangeY < 0` is a target that has overtaken (ahead);
`rangeX > 0` is to the right. See `RadarV2Decoder.decodeTarget` and the
canonical spec for the full derivation. An earlier big-endian "25.6 m
zone-counter" reading (separate low byte, 3-bit zone, separate i8 `rangeX`)
was wrong and is retracted.

### Size template

Bytes [5] and [6] usually read 0 for a new track's first frames, then take a
class template, most often 4.00 x 1.75 m. On the frame they lock, `rangeY` steps
further back by about half the template length (canonical spec, "`rangeY`
steps when the size fields lock"). The decoder carries both onto `Vehicle` as
`templateLengthM` / `templateWidthM`, 0 until locked. The overlay draws a
locked target's box centred on `rangeY`, so its near edge sits half a
template closer (`boxSpanM`); the alert path still reads `rangeY`.

### Speed

The decoder takes closing speed straight from `byte[7]` (x0.5 m/s; negative
= approaching). An earlier revision ignored byte[7] and derived speed from
frame-to-frame `rangeY` deltas; byte[7] is the radar's own approach-speed
signal and is smoother, so the delta method was dropped.

## V1 stream (`6a4e3203`) - range-only fallback

V1 and V2 are mutually exclusive: the radar streams one or the other, and
reaching V2 (via the enabling sequence) is what keeps V1 silent. On a radar
that exposes `6a4e3204`, the app targets V2 only and never subscribes
`6a4e3203`, so V1 frames are not received and never appear in the capture
log. A failing handshake on such a radar leaves the overlay empty until V2
reconnects; it does NOT fall back.

On a radar whose service table carries no `6a4e3204` at all there is no V2
to lose, and after the handshake aborts the app subscribes `6a4e3203` and
decodes it with `RadarV1Decoder`. That stream carries range and nothing
else, so the decoder writes fail-closed sentinels for closing speed and
lateral position: the awareness beeps and the all-clear work, while the
urgent cue and close-pass detection stay shut, and the ride record leaves
the never-measured quantities null rather than logging a zero. The argument
is `RadarV1SafetyTest`; read it before widening this path. See
`bike-radar-docs/PROTOCOL.md` for the full V1 layout.

## Battery read (both devices)

Standard BLE Battery Service (`0x180f` / `0x2a19`).

Read paths:

1. **Direct read** (`BatteryReader.doReadBattery`). It starts from three
   places:
   - a scan sighting (`BatteryScanReceiver`); the scan reports a device
     once each time it comes into range;
   - the known-device cache, when the service starts or Bluetooth comes
     back on (a short active scan runs when no cached device is still
     paired);
   - a new pairing.

   Only a paired radar or the selected Vue, paired, is ever read, by this
   path or the dashcam probe's
   (`BatteryReaderTest.aDeviceNotPairedGetsNoBatteryRead`). For the selected
   radar, any of the three starts the radar link instead of a read. While the
   dashcam light auto-mode is on, any of the three starts the camera light
   link for the selected Vue instead. Throttled to one read per device per
   5 min (`DeviceStarter.scheduleRead`). After a read that answers with a
   percentage, the throttle is armed unless the reading's HA send fails or
   alerts are paused, so the next sighting reads again. While alerts are
   paused, a sighting or a new pairing starts no read; what each does to a
   link is in [`RADAR_LINK.md`](RADAR_LINK.md) and
   [`CAMERA_LINK.md`](CAMERA_LINK.md). The cache replay still reads, but
   sends nothing to HA.
2. **On the radar link**: step 3 of the subscribe order reads `0x2a19` and
   puts the value on the battery bus, not HA. A radar whose handshake
   aborts later still reports a battery this way. The step then subscribes
   the CCCD.
3. **Dashcam probe**: while the radar link is open, for 15 min after it
   drops (`IdleGate`), and past that while the dashcam walk-away alarm
   still needs to hear the camera, `DashcamProbe` reads the selected Vue
   directly. It reads once the camera has gone 20 s without being heard,
   or 20 s without being seen. While the dashcam walk-away alarm can
   sound, it reads once the camera has gone 2 s without being heard. An
   answered read or an established camera light link counts as
   hearing it. It bypasses the throttle, and failing reads back off while
   the radar link is open. Its readings go to HA the same way a direct
   read's do, so not while alerts are paused.
4. **On the camera light link**: the Vue's handshake runs step 3 too.
   `CameraLightLinkController` puts that read and each `0x2a19` notify on
   the battery bus and offers each one the bus accepts to HA, unless alerts
   are paused.

The rear radar NOTIFIES `0x2a19` at ~5 s intervals once that CCCD is
enabled. The decode loop in `connectAndRun` puts each reading on the
battery bus and offers each one the bus accepts to HA, unless alerts are
paused. While the radar link runs, no direct read of the radar starts.

While alerts are paused, no path offers a reading to HA
(`BatteryReaderTest.aPausedRiderSendsNothingToHomeAssistantYetTheReadStillCounts`,
`DashcamPausedTest`, and the `aPaused*` tests in
`RadarLinkStreamingTest` and `CameraLightLinkControllerHarnessTest`).
Every reading offered goes out when it differs from the last one sent, or
5 min or more after the last successful send (`HaPublisher.sendBatteryIfDue`).

On the range-only fallback, `RadarLinkController.readLegacyBattery` makes
the same read beside the V1 loop, and subscribes after any non-empty
answer, whether the bus accepts it or not. The V1 loop handles the notifies
the same way.

## Capture log format

Capture logging is off by default. With it on (Debug screen), each session
writes a capture log to
`/sdcard/Android/data/es.jjrh.bikeradar/files/captures/bike-radar-capture-<stamp>.log`,
gzipped to `.log.gz` once closed. Format:

```
<unix_ms> <char_tail_4hex> <hex_bytes_no_spaces>
# free-form comment lines start with '#'
```

The 4-hex char tag is `uuid[4..8]` — the meaningful nibbles, not the
shared `...9a66` suffix that all Garmin custom characteristics end in.

Retention: the service keeps up to `MAX_CAPTURE_LOGS` real captures on
disk. Files smaller than `MIN_USEFUL_LOG_BYTES` (sessions where the radar
never got past "connect attempt") are pruned as no-signal noise.

## See also

- **<https://github.com/partymola/bike-radar-docs/blob/main/PROTOCOL.md>** — full
  vendor-neutral spec with reference decoders and open questions.
- `app/src/main/java/es/jjrh/bikeradar/Uuids.kt` — the UUID constants.
- `app/src/main/java/es/jjrh/bikeradar/EnablingSequence.kt` - handshake recipe.
- `app/src/main/java/es/jjrh/bikeradar/RadarV2Decoder.kt` — V2 decoder.
- `app/src/main/java/es/jjrh/bikeradar/RadarLinkController.kt` - the radar
  connection.
- `app/src/main/java/es/jjrh/bikeradar/DeviceStarter.kt` - sighting
  dispatch and battery scheduling.
- `app/src/main/java/es/jjrh/bikeradar/BatteryReader.kt` - the direct
  battery read.
- `app/src/main/java/es/jjrh/bikeradar/CameraLightLinkController.kt` - the
  Vue's light link.
- `app/src/test/java/es/jjrh/bikeradar/RadarV2DecoderTest.kt` — decoder
  unit tests.
