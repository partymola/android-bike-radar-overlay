# Changelog

## v1.15.0 - 2026-12-05

This release is about the overlay strip. You can now make it shorter, and on a radar that reports distance only it can be narrower still and its cars no longer fade with distance. On Android 12, taps now reach the app underneath the overlay.

### While you ride

- **Easier to see cars on a radar that reports distance only**
  - Cars further back faded and were hard to pick out over the app underneath. They are now drawn as solid as the nearest one, with a thin dark outline so cars close together stay apart.
- **Taps reach the app underneath on Android 12**
  - On Android 12, the app underneath the overlay now gets your taps, and the overlay is slightly see-through, as on Android 13 and later.
- **A tidier screen after a reconnect**
  - The "Rear radar disconnected" message stays down once the radar is sending again.

### In Settings

- **More ways to fit the overlay to your screen**
  - Overlay height shortens the overlay, down to 70%, so the bottom of the app underneath stays in view. Cars are then drawn closer together.
  - On a radar that reports distance only, Narrow overlay makes the overlay narrower still. The alert distance number is then left off, and the dashed line still marks it.
  - Fade distant vehicles chooses whether cars fade as they get further away. It is on by default for a radar that also reports speed, and off for one that reports distance only.
- **Easier to use**
  - In landscape, the dashcam light-mode list scrolls, so every choice keeps its full size.
  - With TalkBack, rows with an Open or Clear button say what it opens or clears, and buttons and rows read naturally in Polish.
  - The Home Assistant token field no longer offers to copy the token.

### If you report a bug

- The capture log notes how wide the overlay is and how see-through its window is each time it appears.

### After installing this version

- On a radar that reports distance only, cars on the overlay no longer fade with distance. To bring the fade back, turn on Fade distant vehicles in Settings, under Alerts, in the Overlay section.
- If your radar reports distance only and Narrow overlay is on, the overlay is now narrower and the alert distance number is left off. For a wider overlay, turn off Narrow overlay in Settings, under Alerts, in the Overlay section.

### For developers

- If you publish a modified build, give it a different name and an application id that does not start with es.jjrh., and don't present it as the original. Unless it is an unchanged copy of a release from here, don't present any build you publish as released by the original author (`additional-terms.txt`).
- The app now uses Compose 1.13 and Material 3 1.5, built with compileSdk 37.1. Build and test tooling updated: AGP 9.5.3, Robolectric 4.18.1, Roborazzi 1.80.0, Gradle 9.9.3, and the release workflow's GitHub release action 3.0.5.

## v1.14.0 - 2026-11-24

You can now choose which side of the screen the overlay strip sits on, and make it narrower. Both are in Settings, under Alerts, in the Overlay section. The overlay also now ends above your phone's navigation bar, so the battery and dashcam warnings at its bottom show in full.

### While you ride

- **An overlay that fits your screen**
  - The overlay now ends above your phone's navigation or gesture bar, so the battery and dashcam warnings at its bottom show in full.

### In Settings

- **Where the overlay sits**
  - Screen side puts the overlay on the left or the right of the screen. It helps where traffic passes on your left, or when the app underneath keeps its buttons on the right.
  - Narrow overlay makes it about 40% narrower. It suits a radar that reports distance only. With other radars, how far a car is to your side is harder to see.
- **Easier with TalkBack**
  - With TalkBack on, the radar and dashcam light-mode choices now say which one is picked.
  - Settings rows that open a list of choices now say that a double-tap changes them.

### For developers

- The ride-recording replay can run every ride mirrored left to right, to check the beeps do not depend on which side traffic passes.

## v1.13.0 - 2026-11-22

The app is now available in Polish, and ride history counts roughly how many vehicles passed you as well as those detected behind you. The car behind you is no longer announced twice when a passing car draws level twice. Several Settings and setup texts now match better what the app does.

### While you ride

- **Fewer repeated beeps**
  - When a passing car read as level with you twice, the car behind was announced twice. Now it is announced once.
- **A clearer battery warning**
  - With "Show which device is low" on, the letters follow your language: R for the radar and D for the dashcam in English, C in Spanish, K in Polish. The dashcam letter used to be V.
  - When the camera-off icon is showing, the radar's low-battery mark sits beside it, and is a dot when the letters are off.
  - Only your radar and the dashcam you picked get a low-battery mark.

### After your ride

- **More from your ride history**
  - The count once called overtakes is now called vehicles detected behind, in ride history and the end-of-ride notification, because it counts every vehicle the radar saw behind you, passed or not.
  - Each ride now also shows roughly how many vehicles passed you. Radars that report distance only, and rides from before this version, show no passed count.
  - The first ride after the app starts now begins when the radar connects, not when the app started, so its times in ride history and its alerts per hour in Home Assistant are right.

### In Settings and setup

- **Polish**
  - The app is available in Polish.
- **Texts that better match what the app does**
  - The battery warning settings now describe what you see on the overlay: one amber dot, or a letter per device.
  - The alert distance help no longer claims your speed changes the distance. It is the distance you set.
  - With an eBike, Settings and setup explain that the beeps come back sooner when you set off after a stop.
  - Light auto-mode's settings now mention the switch at sunrise as well as at sunset.
  - The dashcam setup cards promise what the overlay does: a warning when the dashcam's battery is low or your phone can't pick it up.
- **Your own alert distance**
  - The example ride in Settings plays at your alert distance and shows it under the strip.
- **Dashcam warning**
  - Choosing a dashcam in Settings now turns on the camera-off warning, as setup already did. Changing to another dashcam keeps your setting.

### If you report a bug

- The connection log notes a connection in which the radar never sent your speed.
- If you press the radar's light button while the app is switching the tail light, the connection log says the tail light answered after your press.

### After installing this version

- In Home Assistant, the ride summary's Overtakes sensor is now called Vehicles detected behind, Close-pass conversion rate is now Close-pass rate (per vehicle detected), and a Vehicles passed (approx.) sensor appears beside them. Existing sensors keep their ids, so automations that use those ids keep working. On a radar that reports distance only, the new sensor reads Unknown.
- If your phone is set to Polish, the app now appears in Polish. On Android 13 and later you can choose the app's language in Android's settings.

### For developers

- Test and build tooling updated: Robolectric 4.18, Roborazzi 1.79.0, Gradle 9.9.1, and the CI's setup-java action 6.3.0.

## v1.12.2 - 2026-11-16

This release tidies up traffic beeps, alert sound and the light auto-mode alerts. Most of it smooths out edge cases you are unlikely to have met. The change you are most likely to notice: if light auto-mode can't switch a light, you now hear about it once, not at every reconnect, and its sound waits for beeps and warnings to finish.

### While you ride

- **Steadier beeps**
  - Beeps hold steady when the radar's own speed reading drops out for a moment. The app no longer mistakes that for you stopping.
  - The all-clear can wait up to 2 s longer after the radar goes quiet for a moment, so it doesn't chime just before a car shows up.
  - With a radar that reports distance only and no eBike data, the beeps keep following the closest car after a brief gap in the radar's data.
- **Better sound**
  - Your music stays lowered, and each beep or warning stays loud, until the last one ends.

### When your radar or dashcam connects

- **A quicker start**
  - With the tail light's auto-switch on, the first beeps come as soon as the radar connects, without waiting for the tail light to switch.
  - With a radar that reports distance only, the first beeps don't wait for its battery reading.
  - With the dashcam light's auto-switch on, dashcam battery levels and side-button presses come through while the app is switching the light.

### When light auto-mode can't switch a light

- **Fewer alerts**
  - You hear about a light that won't switch once, not at every reconnect and again at dusk and dawn.
  - If it switches and later fails again, or on your next ride, you hear about it again. Other repeat failures update the notification without a sound.
  - Its sound waits until no beep or warning is playing, alerts aren't paused and you're not on a call.
  - No alert when a light only failed because the radar or dashcam disconnected or went out of reach.
  - The alert goes away once the light does switch, or when the app stops.
- **Clearer alerts**
  - The alert names the light and says to look at it. The tail light's alert is now titled "Tail light".
  - In Android's notification settings, these alerts now sit under "Light auto-mode", not "Dashcam light". Your settings for them are kept.
- **Your choice stands**
  - Pressing the radar's light button while the app is switching the tail light stops the app trying again.

### If you report a bug

- The connection log now records when the tail light's failure alert sounds, and why a tail-light switch did not finish.

### After installing this version

- For the light alert, your next ride starts when the radar or dashcam comes back after your "Idle radar after" time (30 min by default).
- Nothing changes in Home Assistant.

### For developers

- An app using the radar interface can get `false` from a tail-light request for a few seconds after the radar connects. Retry a `false` answer that comes then.
- The walk-away alarm and the alert beeps now take turns when setting the alarm volume.
- The contributor notes in AGENTS.md are split across RADAR_LINK.md, CAMERA_LINK.md, LICENSING_NOTES.md, ARCHITECTURE.md and AUDIO_DESIGN.md.

## v1.12.1 - 2026-11-15

### Fixes

- **The all-clear now waits for the radar's next update before it sounds.** Before, a few seconds without any update from the radar could chime the all-clear with a car still behind you.
  - The same pause could also repeat an urgent warning, or count a car toward a beep, from the last car data the radar sent.
- **With Home Assistant set up, the radar picture no longer freezes for several seconds when Home Assistant does not answer.** Before, a battery update sent while Home Assistant was out of reach could hold the radar's data for up to about 6 s, long enough for the app to drop the radar.
- **With the radar tail light's auto-switch on, a radar whose tail light is slow to answer is no longer dropped as it connects.** Before, the app could disconnect it and try again, over and over, with a notification each time that it couldn't switch the tail light.
- **With Home Assistant set up and the dashcam light's auto-switch on, the dashcam no longer waits on Home Assistant for its battery and light-mode sends.** Before, while Home Assistant did not answer, the dashcam's battery readings and side-button presses could reach the app seconds late.
- **A radar or dashcam battery reading that is not a percentage is now ignored.** Before, it could show as 255% and go to Home Assistant.
- **A radar that reports distance only now keeps updating its battery after a battery reading that is not a percentage.** Before, its battery could stay blank or stuck at an old value for the rest of the connection.
- **The ride's overtake count now includes a car the radar tracked under a number it had used before in the same ride.** Before, that car was not counted. Radars that report distance only count as before.
- **The Home Assistant test now allows each step 10 s to connect and 10 s to answer.** Before, a slow remote connection could fail it after 3 s.
- **A Home Assistant address with no dot in its name, like http://homeassistant:8123, is now accepted with http://.** Before, setup and Settings refused it and asked for https://.
  - A name of one or two letters is still refused, as it could be a country's web domain.
  - The Privacy screen now lists such names among the home-network addresses.

### Security

- **A Home Assistant address written with a leading zero, like http://010.1.1.1, is no longer accepted with http://.** Before, the app took it for a home-network address and sent your token to it in plain text. Some software reads such an address as a different one, which can be public.

### Improvements

- **A failed send to Home Assistant now reads "Send failed", and the home screen says "Couldn't send to Home Assistant".** Before, both said Home Assistant was unreachable, also when it had answered.
- **The Privacy screen now says your Android backup carries the Bluetooth address and name of each radar and dashcam the app found or you picked.** Setup now says your choice of radar and dashcam goes into the backup too.
- **The Privacy screen and setup now list your radar's and dashcam's Bluetooth names among what goes to your Home Assistant.** Home Assistant uses them to name their devices.

### Bug reports

- When the connection log records the app dropping a silent radar, it now says what the app was doing at the time.

### Upgrading

- Still works on Android 12 and later.
- If your Home Assistant address has a leading zero, like http://010.1.1.1, remove the zero, as in http://10.1.1.1, or switch to https://. Until you do, Home Assistant gets no updates.
- While the radar is sending car data, a beep or urgent warning can come up to one radar update (a fraction of a second) later than before, or, rarely, not at all.
- The overtakes count, in the app and in Home Assistant, can read higher on the same ride, and the close-pass rate lower.
- Other ride figures (distance, time with traffic, tightest clearance, close passes, alert rates) can differ slightly, as they now count radar updates only.

### For developers

- The cue-ledger replay now covers a stopped rider's and a slow rider's urgent warnings.
- The coverage floors are raised close to measured coverage.
- The release APK boot test also runs on Android 16.
- The stream watchdog now starts with the decode loop, after the connect-time writes.

## v1.12.0 - 2026-11-14

### Fixes

- **The dashcam's walk-away alarm now sounds, and repeats, while the phone still picks up the dashcam.** Before, it could stay silent with "Radar off for" at 30 s or longer. At 15 s it could stop early.
  - It repeats every 5 min until you dismiss it or the phone stops picking up the dashcam.
  - Without the dashcam light's auto-switch (Settings -> Light auto-mode), it stops about 15 min after the radar goes off. A repeat that starts just after that is not cut short.
- **"Remind in 2 min" on the dashcam's walk-away alarm now sounds again after 2 min.** That holds while the phone still picks up the dashcam. Before, the reminder could fail to come.
- **The dashcam's walk-away alarm stays quiet if the radar goes off while you are moving.** The same goes for the 30 s after you stop. Before, the radar going off mid-ride could set it off.
  - With eBike data on and Bosch Flow running, it still sounds if you lock the bike and walk off.
  - With a radar that reports distance only and no eBike data, the alarm can still sound mid-ride.
- **With the dashcam light's auto-switch on, the app now sees you switch the dashcam off.** Its walk-away alarm then does not start, and stops if it was sounding. Before, it could sound beside you after you switched the radar off, then the dashcam.
  - The radar's walk-away alarm no longer names a dashcam you had already switched off.
- **The app no longer crashes again and again after you stop allowing Nearby devices.** Before, Android kept restarting the app and it crashed each time.
- **Picking a radar while it is already on now connects to it.** Before, the app waited until the radar was switched off and on again.
  - The same goes when the app starts, Bluetooth comes on or a pause ends.
- **A radar you unpaired no longer blocks the radar you have paired.** Before, the app could wait for the old one forever and never connect to yours.
- **With a radar picked, the app no longer starts a connection to another radar when it cannot read your paired devices.** That happens when it starts with Bluetooth off.
- **A paired device that only has "rear" in its name no longer shows as your radar.** A rear light is one example. Before, the warning for riding without the radar could sound for it.
  - If it is your radar, pick it under Pair on the home screen.
- **The app no longer opens a second connection to a radar you picked, just to read its battery.** It did this for a radar it doesn't recognise by name.
- **A radar that reports distance only keeps its note on the home screen and in Settings while it is off.** The note says it can't count close passes. Before, with close-pass counting on, the Close passes card showed 0 for this ride between rides.
- **With Bluetooth off, the radar and dashcam screens in Settings now say so.** So does the dashcam picker. Before, they showed a paired device as not paired, or offered to pair it again.
  - With Nearby devices not allowed, the first Settings screen and the dashcam screen now say that too.
- **The Home Assistant test says what failed and what to do, in English and Spanish.** Before, it showed raw error text.
  - The Home Assistant screen's last error uses the same words, and says when MQTT is missing.
- **Setup no longer saves a Home Assistant address the app cannot use, and offers Skip for now.** One example is http:// outside your home network.
- **A router's page or other web page at the address no longer passes the Home Assistant test.** Before, it could pass and be saved.
- **A passing Home Assistant test clears an old "Unreachable" error.**
- **Settings drops a Home Assistant test result if you edited the address or token meanwhile.** Before, it showed and saved that result.

### Breaking

- **The Home Assistant close-pass conversion rate now counts only the overtakes seen while close passes were counted.** On a ride where you switched close-pass counting on or off partway, it reads higher. If an automation reads it, check it still does what you want.
  - The sensor is `close_pass_conversion_rate`. On other rides it can read slightly higher.

### Improvements

- **Setup and Settings use the same words for Home Assistant.** A passing test reads "HA: saved" on both, and the token field is "Long-lived access token".
- **Screen readers now announce the Home Assistant test buttons as buttons.** The dashcam screen's Pick and Change button too.

### Battery

- **With a dashcam set up and its walk-away alarm on, the phone stays awake after the radar goes off.** It stays awake until that alarm sounds or can no longer sound. This lasts at most your "Radar off for" time plus 15 s. This is so the phone's sleep does not delay the alarm.
  - While the alarm can still sound, the app checks the dashcam every few seconds, not every 20 s. For a dashcam left on, that lasts until you dismiss the alarm or about 15 min pass. These checks do not run while the dashcam light's auto-switch holds its connection to the dashcam.
  - Home Assistant gets the dashcam's battery level only when it changes, or every 5 min.
- **The phone can now stay awake for up to 5 min after you switch the radar off on arrival, or after it drops while you ride.** That applies when it goes off while you are moving or within 30 s of stopping, with or without a dashcam. It needs a radar that reports speed. It stops when the radar reconnects or the ride summary is posted, usually about 3 min later. Before, it could stop about 20 s after the radar went off.

### Bug reports

- The connection log now records when the dashcam's walk-away alarm arms, sounds and stops. It also says why the alarm did not arm.
- The connection log notes when the app does not start because Nearby devices isn't allowed. It also notes a link moved off an unpaired radar.
- The capture log's `urgent-pass-open` line now ends in `fallback=fit` or `fallback=none`. It says whether a fit over the whole approach was passed over.
- The report you copy for a bug report now says whether a distance-only radar is remembered. It also names more Home Assistant failure causes.
- The hardware report form now says to pick an unrecognised radar before recording setup.

### Upgrading

- Still works on Android 12 and later.
- If your radar shows as not paired after installing this version, pick it under Pair on the home screen.
- Beeps, the urgent warning and the all-clear are unchanged.
- After installing this version, the dashcam's walk-away alarm may sound where it stayed silent before. That happens if you carry the dashcam away switched on, or switch it off well after the radar.
- With a radar that reports speed, the dashcam's walk-away alarm no longer sounds if you switch the radar off within 30 s of stopping. It still does if eBike data shows the bike locked after.
- With a radar that reports distance only and no eBike data, the dashcam's walk-away alarm may now sound mid-ride.
- Some phones may miss a repeat of the dashcam's walk-away alarm while the screen is off. This applies without the dashcam light's auto-switch.
- If Bluetooth is turned off before the dashcam's walk-away alarm has sounded, the alarm stays quiet. It can sound the next time the radar goes off.
- In Home Assistant, the close-pass conversion rate can read higher. The dashcam's battery level now arrives only when it changes or every 5 min. Nothing else changes in Home Assistant.

### For developers

- Android Gradle plugin 9.5.1, Roborazzi 1.78.0, Gradle 9.9.0, gradle/actions 6.4.1, softprops/action-gh-release 3.0.4, actions/setup-java 6.2.0.

## v1.11.0 - 2026-11-05

### Fixes

- **A radar you picked from the paired list shows its own battery.** Before, the home screen, Settings and apps that use your radar could show no battery for it, or another device's.
- **With no radar paired, a dashcam no longer counts as your radar.** The home screen and Settings now ask you to pair a radar, and the dashcam's battery no longer shows on the radar row.
  - With only a dashcam paired, the warning for riding without the radar no longer sounds.
- **A radar whose Bluetooth name gives only the brand now shows as not paired until you pick it under Pair on the home screen.** Before, it showed as paired but never connected.
  - Until you pick it, the warning for riding without the radar stays off.
- **With Nearby devices not allowed, setup and the dashcam picker send you to Permissions.** Before, they said nothing was paired and sent you to pair again.

### Breaking

- **On a ride where close passes weren't counted, the Home Assistant close-pass sensors read Unknown, not 0.** If an automation reads them as 0, check it still does what you want.
  - That is a ride with close-pass counting off, with a radar that reports distance only, or where the radar never reported your speed.
  - The sensors are Close passes, Grazing passes, HGV close passes and Close-pass conversion rate (`close_pass_count`, `grazing_count`, `hgv_close_pass_count`, `close_pass_conversion_rate`), and on such a ride these fields are also missing from every ride-summary sensor's attributes.

### Security

- **Serial numbers in device names are hidden in more places.** The connection log on the Debug screen and the crash reports you share now hide them too, and more of the shapes a serial number takes are caught.
  - The connection log and crash reports already on the phone are masked once after installing this version.

### Improvements

- **The dashcam picker's buttons are easier to tap, and screen readers announce its rows as choices.**

### Bug reports

- The connection log now records what the app sets the radar's tail light to, and whether the radar took it.
- The capture log now records each beep held back while you were stopped.
- The report you copy for a bug report no longer says a Home Assistant address was tested after you edited it in setup.

### Upgrading

- Still works on Android 12 and later.
- If your radar shows as not paired after installing this version, pick it under Pair on the home screen. Until you do, the warning for riding without the radar stays off.
- Beeps, the urgent warning and the all-clear are unchanged. Nothing else changes in Home Assistant.

### For developers

- Android Gradle plugin 9.5.0, Roborazzi 1.77.0, Gradle 9.8.2, actions/setup-java 6.1.0.

## v1.10.0 - 2026-10-30

### Features

- **The walk-away alarm sounds if you walk off with the radar still on.** It learns from 3 ordinary switch-offs first. Not on radars that report distance only. Tried so far on one phone and one radar.
  - It stays quiet if the radar drops while you ride or within 30 s of stopping, and waits, for up to 2 minutes, while the phone keeps finding the radar.
  - On after installing this version, unless you had turned the dashcam's walk-away alarm off. The switch is in Settings -> Alerts.
- **Setup can pick a radar the app doesn't recognise by name.**

### Fixes

- **After a car passes you, the app now beeps for the next car behind.** Before, that car could pass you without a sound. A few still can.
  - The app also beeps for a car that overtakes the one you heard about, while both are behind you.
  - It beeps for how far back that car is, so two beeps after three means it is at mid distance.
- **The number of beeps no longer goes down until the app sees the car you heard about pass you.** Before, two beeps after three could be about a car further back, which sounded like the close car dropping back.
  - A radar that reports distance only sees fewer passes. On one with no data from an eBike, the number can go down a few seconds after the radar loses the cars that got the higher number.
- **Declining Notifications no longer turns off the beeps and the overlay.** On Android 13 and later, the radar needs only Nearby devices now.
  - Without Notifications, you can't silence the walk-away alarm.
- **Allowing Nearby devices in Android's settings starts the radar when you come back to the app.** Before, it stayed off until you restarted the app or the phone.
- **Stop scanning now keeps the radar off.** If the app had closed unexpectedly, the radar could reconnect by itself while the app was open, or when you swiped away an old walk-away alert.
- **The dashcam's walk-away alarm no longer needs the overlay's camera-off warning.** With that warning off, the alarm never sounded and its settings were hidden.
  - If that warning was off, installing this version turns the dashcam's alarm off once. Turn it on in Settings -> Dashcam.
- **The dashcam's walk-away alarm no longer keeps sounding after the radar comes back.** It could ring at full volume for up to a minute.
  - It could also start just as the app stopped, with nothing left to stop it.
  - Tapping Dismiss or Remind in 2 min could start it again.
- **Light auto-mode uses your area, not London, even if you don't open the app before you ride.** Before, those rides used London's sunset.
  - The app keeps one rough area on the phone, outside your backup.
- **Choosing a different radar works straight away.** Before, the old radar stayed connected until you restarted the app.
- **A radar paired while the app is running now connects.** Before, it waited until the radar left range and came back.
- **Unpairing the radar no longer leaves the app trying to connect to it**, on Android 13 and later.
- **A headset with "rtl" in its name is no longer taken for a radar.** It could stop your real radar from connecting.
- **An eBike paired while the app is running now sends data.** Before, it showed Not paired until you restarted the app or Bluetooth.
- **Setup's Home Assistant test checks MQTT too.** It said connected even when MQTT was missing.
- **A ride no longer shows twice in ride history**, or makes it crash.
- **Ride history and the ride summary no longer say "0 close passes" when close passes weren't being counted.**
- **A failed alert sound now suggests restarting the phone.** Before, it said to check the media volume, which was never the cause.
- **The home screen links to ride history whenever you have one.** Before, it needed close-pass counting on.

### Security

- **The report you copy for a bug report hides serial numbers in device names.**

### Improvements

- **If Nearby devices or Notifications isn't allowed, the home screen says which and opens Permissions.** Before, it said "Radar not paired" or "Waiting for radar".
- **The home screen says when it is still connecting to the radar.**
- **Pair lets you pick your radar when it is paired under another name.**
- **Bigger buttons, and clearer for screen readers.**
- **Alert sounds and the example ride now say what two and three beeps mean: a vehicle at mid distance, and one close to you.**
- **The eBike screens say what the app reads from the bike.**
- **A rule meant to keep beeps on during slow climbs is gone.** On the developer's rides it never changed a beep.

### Battery

- **When the radar disconnects and may have been left on, the phone stays awake for up to 35 s.** This stops the phone's sleep from delaying the walk-away alarm.
  - Within 2 minutes of the drop, it can stay awake for up to 35 s again each time the phone reaches the radar but loses it before it sends data.

### Bug reports

- The logs you can send with a bug report now include your alert settings and how each radar connection ended. They also say why each beep sounded.
- Bug reports can be written in Spanish.

### Upgrading

- Still works on Android 12 and later.
- On the developer's rides there were a few more beeps in traffic, so alerts per km and per hour rise a little, in the ride summary and in Home Assistant.
- Nothing else changes in Home Assistant, in which radars work, or for other apps that use your radar.
- On a new phone, and after a system update or a change of radar, the radar's walk-away alarm learns your switch-offs again.

### For developers

- The privacy check runs on every push. Kotlin Compose plugin 2.4.21, Gradle 9.8.1, actions/upload-artifact 7.0.2.

## v1.9.0 - 2026-10-09

### Fix

- **A radar that connects but never sends data now counts as off.** A radar that connected and then failed its startup exchange on every attempt was treated as on each time. The drop alert restarted its wait and never sounded, the warning for riding without the radar read it as on, and the walk-away alarm was held off. So you could ride with no rear cover and nothing to tell you. The radar now counts as on from the first data it sends, and its status reads "Connecting…" until then.
- **Switching eBike data on or off takes effect at once.** Switching it off, in Settings, by going back in setup, or by answering "I don't have one" there, left the app still reading the bike, so the warning for riding without the radar could still sound. Switching it on in Settings did nothing until the app restarted, although Settings said the data was on. Switching it off now also forgets the bike's last reading, which the forgot-to-lock reminder and the drop banner's "but bike unlocked" used with no age limit.
- **Close passes are measured where the vehicle draws level with you.** The clearance was the tightest reading within 3 m behind you, often a car still in line just before it pulled out to pass. It is now the middle reading of those within 2 m. A close pass's closing speed is now the fastest approach reading within 40 m behind you, where it was the reading as the vehicle drew level, which is often near zero.
- **A vehicle that closes fast off to the side and moves in towards you as it slows is now counted.** A pass used to count only if, at one moment, the vehicle was both closing fast and within 1.5 m to the side (2.0 m with you above 30 km/h). The clearance is now judged only where it passes, against your Lateral clearance threshold.
- **One vehicle's close pass can no longer be credited to the next.** The radar can reuse one vehicle's ID for the next one straight away, and the new one could then be logged on the first one's approach.
- **Readings closing faster than 126 km/h no longer count in close passes or the ride's peak closing speed.** Such a reading no longer sets the ride's peak closing speed, and no longer starts a close pass or sets its closing speed, whatever "Warn up to" is set to. The radar's phantom readings fall there, but so can a real vehicle, so this changes only the statistics and logged passes: beeps and the urgent warning still follow "Warn up to".
- **The ride's tightest clearance counts only vehicles overtaking you.** It took any vehicle within 3 m behind you, so a car queued behind you, or one creeping past while you were stopped, usually set it. It now counts a vehicle only once it has closed in at your Minimum closing speed, and only while you ride at about 7 km/h or more. It takes each vehicle's clearance where it drew level, once the radar stops following it. A vehicle the radar lost in a dropout is left out. A logged close pass now also sets it when it is tighter.
- **The overlay redraws when the radar switches between its two data streams.** The same vehicles reported on the other stream could keep their previous colours until something moved.

### Breaking

- **Home Assistant close-pass events change meaning, under the same names.** `min_range_x_m` is now the clearance where the vehicle drew level, and `range_y_at_min_m`, `ts`, `side`, `rider_speed_kmh` and `vehicle_size` come from that same moment. `closing_speed_kmh` is the fastest approach reading within 40 m, so it reads higher. `threshold_m` is now your Lateral clearance threshold, where it was an internal limit of 1.5 or 2.0 m. Which passes are logged changes too, for the reasons under Fix: on the developer's recorded rides, at the default close-pass settings, they fell from 16 to 14. If an automation triggers on a threshold, check it still fires where you want.
- **The ride summary's counts, clearance and closing speeds read differently.** `close_pass_count`, `grazing_count`, `hgv_close_pass_count` and `close_pass_conversion_rate` move with the passes logged, and grazing is judged on the new clearance. `min_lateral_clearance_m` ("Tightest clearance") reads wider and is Unknown on more rides. `peak_closing_kmh` ("Peak closing speed") no longer goes above 126 km/h. `closing_speed_p90_kmh` reads higher. The `tightest_pass` attribute's clearance, distance behind and time come from where the vehicle drew level, and its closing speed reads higher. The ride history on your phone moves the same way, with or without Home Assistant, and rides recorded before this version keep their old figures. Check ride-summary automations the same way.

### Features

- **Experimental: hold the urgent warning for a vehicle already off to one side.** "Hold the urgent warning for vehicles to the side" is the first row in Settings -> Experimental, off by default. When a vehicle closing fast is already off to one side and too little of its approach has been seen to tell where it will pass, the urgent warning holds off briefly, and stays quiet if the vehicle then looks set to pass wider than your urgent warning clearance. The cost is that the warning for a close vehicle can come later, or not at all, and the switch's description says so. On the developer's recorded rides, at a 30 m alert distance, it removed eight urgent warnings, none of them for a vehicle that passed within 2 m of the radar, and delayed the first warning for eight vehicles that did by about a third of a second typically and 0.7 s at most.

### UX

- **The close-pass settings say what they count.** Lateral clearance threshold: "Counts overtakes that pass closer than this to the middle of your bike." Minimum rider speed: "Counts a pass only if you were at least this fast as the vehicle closed in."
- **"Warn when riding without the radar" says it needs eBike data on and Bosch Flow running.** It said only "With a Bosch eBike", so an owner with eBike data off could read it as covering them. The range-only radar's card in Settings, the README and the compatibility notes now say the drop alert needs the same.
- **The Home Assistant device is now named "Bike Radar <device>".** The entity names Home Assistant shows start with it, unless you renamed the device there. Home Assistant keeps the entity ids you have, and on current Home Assistant a new install's ids start with `bike_radar`.

### Diagnostics

- **The connection log notes a radar's first data and an eBike data switch-off.** Its line for the warning for riding without the radar now rounds the ride time up, like the wait it is compared with, so a warning on time no longer reads as a second early.
- **The capture log's urgent warning lines say whether the experimental wait was on.**

### Compatibility

- minSdk unchanged at 31; targetSdk unchanged at 36. The fix for a radar that never sends data can make the drop alert, the warning for riding without the radar and the walk-away alarm sound where they stayed silent, and switching eBike data off now stops that warning. The experimental wait changes nothing unless you turn it on. The Home Assistant device is renamed, as under UX. No change to the Home Assistant topics or which values are sent, beyond the meanings under Breaking, to which radars work, or to the cross-app contract. Ride history entries written from this version are marked version 2 in the stored file.

### Internal

- The Privacy screen check now reads the Privacy screen's own text, in both languages. Tests pin the warning for riding without the radar through the service, a radar failing its startup exchange, the legacy stream's first frame, and how close passes are measured. An unused eBike service action is removed.

## v1.8.1 - 2026-10-06

### Fix

- **"Warn up to" now starts at No limit.** In 1.8.0 it started at 126 km/h. Anything reported closing faster got no beep and no urgent warning. A real vehicle can close that fast, and it is the one you most need to hear. That default came from phantom readings on the developer's own rides, too narrow a base to apply to everyone. If you moved the slider yourself, your choice is kept. To quiet fast phantom readings again, choose a speed in Settings -> Alerts. 126 km/h was the 1.8.0 setting.

### Compatibility

- minSdk unchanged at 31; targetSdk unchanged at 36. If you never moved "Warn up to", beeps and urgent warnings come back for anything reported closing faster than 126 km/h, and so does the all-clear that follows them. Alerts per km count beeps and urgent warnings, so they can rise in the ride summary and in Home Assistant, and so can alerts per hour in Home Assistant. No change to the Home Assistant topics or entity names, to which radars work, or to the cross-app contract.

## v1.8.0 - 2026-10-06

### Features

- **With a Bosch eBike, a warning when you ride without the rear radar.** It needs a paired radar, and Bosch Flow connected to the bike. After your eBike has shown you riding for 90 seconds with no radar connected, you hear the drop alert (three low pulses), and the overlay shows "No rear radar" and "Is it on?". The sound plays up to three times, 3 minutes apart. The banner stays while you ride, until the radar connects. Then you hear one low pulse, the sound for the radar coming back. An idle reconnect interval over 50 seconds lengthens the wait, and the switch's description shows how long. Before, the drop alert stayed silent on the first ride after the app restarted. With the radar still off on a later ride, it sounded at once and repeated every 3 minutes. Both now get this warning instead, and so does riding on after a lock with the radar dead for a few minutes. The switch is in Settings -> Alerts, under Connection, and turning it off silences all of these.
- **Vehicles are drawn to scale on the overlay, starting from their front.** Each vehicle is drawn at the size the radar gives it. Nearer ones are drawn on top. Boxes keep a vehicle's shape on a phone in landscape. Before, every vehicle was a small box centred on the distance the radar reports. Once the radar sizes a vehicle, that distance jumps back by about half its length. So a car's front could appear over a metre further away than a moment before. A vehicle not sized yet is drawn as a standard car.
- **Set the fastest approach the alerts warn about.** "Warn up to", in Settings -> Alerts, defaults to 126 km/h. Anything reported closing faster gets no beep and no urgent warning, real or not. It still shows on the overlay and still holds back the all-clear. The radar sometimes reports a phantom closing at an implausible speed with nothing behind you. This keeps the faster ones quiet. The speed is how fast something closes on you, not its road speed. Choose 126, 144, 162 or 180 km/h, or no limit.

### Fix

- **A vehicle far to the side can no longer hide a real car's beeps.** Beeps describe only the closest vehicle. A target more than 10 m to the side was set aside only after it was picked as the closest. So a car on a parallel street could keep a real one behind you quiet. It is now set aside before the closest is picked. It still holds back the all-clear, but it no longer causes a beep or an all-clear on its own.
- **Debug screenshots are no longer kept forever.** Periodic screenshots from the Debug screen were saved once a minute and never deleted. Only the newest 30 are now kept. The first start after updating keeps only the newest 30, so copy off any others you want before you update.

### UX

- **The Privacy screen now covers periodic screenshots.** It says each one shows the whole screen, including the app underneath. It also says they are taken whenever the radar is connected, even if another app has hidden the overlay. The Debug switch and its notification now say so too.
- **The Privacy screen and the README now say where ride history and logs are kept.** Ride history, capture logs, periodic screenshots, crash reports and the connection log are files in the app's own folder. Other apps can't open them on their own. Your Android backup and the phone-to-phone transfer leave them out. They can be copied to a computer over USB.
- **The Alert sounds page says three low pulses can also mean you are riding without the radar.**

### Diagnostics

- **The connection log records each warning for riding without the radar.** It notes how far into the ride the warning came, and the wait that applied.

### Compatibility

- minSdk unchanged at 31; targetSdk unchanged at 36. Three changes above affect when an alert sounds. They are the warning for riding without the radar, the approach speed limit, and targets far to the side. The first also changes the drop alert for an eBike rider whose radar was already off, as its bullet says. No change to the Home Assistant topics or entity names, or to which values are sent. Alerts per km and per hour count beeps and urgent warnings, so they follow those alert changes. No change to which radars work, or to the cross-app contract.

### Internal

- A test now pins which of the app's receivers and services other apps can reach. Gradle 9.8.0, Roborazzi 1.76.0, androidx core 1.19.1, navigation-compose 2.10.2 and gradle/actions 6.4.0.

## v1.7.1 - 2026-10-01

### UX

- **The Privacy screen and the README now list what the ride summary sends to your Home Assistant**, and say it is updated every minute during the ride: start time, distance, overtake and close-pass counts, the close-pass rate, closing speeds, clearances, time with traffic behind you, alerts per km and per hour, and the tightest pass with its time, side, vehicle size, clearance, closing speed and distance behind.
- **The example ride, the volume step and the Alert sounds page now say why the volume buttons can change your wake-up alarm.** On those screens the phone's volume buttons change how loud the alerts are, and alerts use the phone's alarm volume so they reach you, which is the volume your wake-up alarm uses too. Only the volume step mentioned it before, without saying why alerts use the alarm volume.
- **In Spanish, the all-clear is now «Carretera despejada»**, in place of «Vía despejada» and «Vía libre». The README's Spanish section calls a close pass an "adelantamiento cercano".
- **In English, the riding-aid notice and the screen-reader summary of the overlay now say "All-clear"**, the name every other screen uses, instead of "Road clear".

### Compatibility

- minSdk unchanged at 31; targetSdk unchanged at 36. No change to when any alert sounds, to what is sent to Home Assistant or its topics and entity names, to which radars work, or to the cross-app contract.

## v1.7.0 - 2026-10-01

### Features

- **Hear the traffic alerts before your first ride.** Right after the "Before you ride" screen, setup now plays a 20-second example ride with the app's own traffic alert sounds, each captioned with what it means: one, two and three beeps as a car closes in, the all-clear once the radar sees nothing left within your alert distance, and the urgent warning for a car closing fast while you are stopped or slow. It plays only when you tap Play, and only while the radar is off.
- **Set the alert volume during setup**, straight after the example ride. Play a test sound and set how loud the alerts are. The slider is the same Alert volume as in Settings, and the phone's volume buttons work on that screen too. They can change your phone's alarm volume, which your wake-up alarm also uses.
- **A new Alert sounds page under Settings -> Alerts** lists the ride's alert sounds with what each means, including the pulses for the radar dropping and coming back, and plays each one when you tap it while the radar is off. It also opens the example ride and the volume step, so riders already set up can use both without going through setup again.

### Fix

- **After a ride, the home screen stops asking "Finished your ride?" once your eBike is off.** Switching the bike off already told the app the ride was over, and the drop alert and its banner already went quiet for it, but the home screen never checked, so the question came up after every ride. It now shows "Waiting for radar", as it does after you tap "I've parked".
- **A bike lock from an earlier ride no longer silences the drop alert.** The app kept the eBike's last lock reading for as long as it ran. On a later ride where Bosch Flow never connected to the bike, that old lock kept the drop alert quiet and hid its banner if the radar failed. A lock the bike has stopped sending is now dropped when a ride starts. On such a ride the drop banner behaves as it does for a rider with no eBike: it leaves out "but bike unlocked" and hides 40 seconds after the drop, unless "Keep the drop warning on screen" is on.
- **The home screen is up to date as soon as you come back to it.** For up to 5 seconds after the phone left standby it could still show the radar as live when it was not, and for up to 5 seconds after you turned Bluetooth on from its banner it kept showing that banner.
- **Settings now shows when Bike Radar blocked an app you allowed.** If an app you had allowed asked to use your radar and could not confirm it was the app you allowed, Bike Radar refused it, yet Settings kept listing it as able to use your radar. Its entry now says it was blocked last time, its Stop sharing dialog says how to let it back in, and the Settings summary of apps using your radar leaves it out. An app blocked before this update is marked only once it is blocked again.

### UX

- **The Alert volume setting now says it sets how loud every ride alert sound is.** Its description said "approach alerts", although the urgent warning, the all-clear and the radar pulses follow it too, and it said the overlay flashes at 0, which it does not.
- **The eBike screens no longer say your eBike's battery goes to Home Assistant.** It never did; only ride information is sent there.
- **On the access question, Stop sharing is now red**, as it is in Settings, so it no longer looks like the Cancel button below it.
- **The "not set up yet" line on the access question now starts with a warning icon**, so it reads as a warning about Bike Radar rather than about the app asking. Its Spanish wording no longer repeats a verb.

### Compatibility

- minSdk unchanged at 31; targetSdk unchanged at 36. The drop alert can now sound on a ride where an old bike lock used to keep it quiet (see Fix); no other change to when an alert sounds during a ride. No change to the Home Assistant topics, entity names or the values they report, to which radars work, or to the cross-app contract.

### Internal

- The ride and the example ride play their sounds through one shared mapping, and the example ride's script runs through the same decider a ride uses rather than choosing its own sounds. Android Gradle plugin 9.4.1, Roborazzi 1.75.0 and setup-android 4.0.4.

## v1.6.6 - 2026-09-27

### Fix

- **Settings keeps showing when an app last used your radar after you save its access again.** Since 1.5.0, saving on the screen an app opens to ask for access reset that to "Not used yet" until the app next used your radar.
- **If an app signed with a different key replaces an earlier one, its access question now starts blank.** It used to open with the earlier app's choices filled in, as though it already had access, although that access never carried over to it.

### UX

- **The access question tells you when Bike Radar is not set up yet**, and to open it afterwards to finish setup.
- **When an app you already allowed asks again, the screen says it already has access, and the top button reads Save.** It used to ask "Share your radar?" and offer Allow, which read like a new request.
- **For an app you already allowed, the line above the buttons now says what Stop sharing does once both switches are off.** It reads "Stop sharing" removes that app's access, where it used to go blank. That line is also now marked for screen readers to announce when it changes.

### Compatibility

- minSdk unchanged at 31; targetSdk unchanged at 36. No change to any alert, to the Home Assistant topics, entity names or the values they report, to which radars work, or to the cross-app contract.

### Internal

- A test now pins that opening the app before setup is finished does not start its background service, even with its Bluetooth and notification permissions granted.

## v1.6.5 - 2026-09-27

### Fix

- **An app asking to use your radar before you have accepted the "Before you ride" screen now shows you that screen, then its question.** Since 1.6.0 such a request was refused without a word, and the asking app could not tell that from you saying no. Now you tap through that screen once and answer the question in the same visit. A request made during a ride, or by an app that cannot be identified, is still refused with nothing on screen.

### UX

- **When an app you already allowed asks again, the screen says how to stop sharing.** A line above the buttons says to turn both switches off, which turns the top button into Stop sharing. The second button now reads Cancel rather than Don't allow, because it leaves your choice as it was.
- **The buttons on that screen stay in place as you flip a switch, at any text size.** The line above them keeps its height when its text changes or goes away. Before, at a large font size, it could shrink and move the buttons under your finger.

### Compatibility

- minSdk unchanged at 31; targetSdk unchanged at 36. No change to any alert, to the Home Assistant topics, entity names or the values they report, or to which radars work. The cross-app contract version is unchanged. An app that asks before the notice has been accepted now gets the notice and the question instead of an immediate `RESULT_CANCELED`; asked during a ride or by an app that cannot be identified, it gets `RESULT_RIDE_IN_PROGRESS` or `RESULT_CALLER_UNKNOWN`, where 1.6.0 to 1.6.4 returned `RESULT_CANCELED`. The contract now documents `RESULT_CANCELED` as meaning nothing changed, with any earlier grant still standing, and says to treat a result code you do not recognise as no grant.

## v1.6.4 - 2026-09-24

### Fix

- **The ride notification no longer says the overlay is hidden during a call.** Since 1.6.3 the overlay shows during a phone or internet call even when another app you allowed has hidden it, but the notification kept saying "Overlay hidden" throughout. It now leaves that line off for the call and puts it back when the call ends.

### Compatibility

- minSdk unchanged at 31; targetSdk unchanged at 36. No change to any alert, to the Home Assistant topics, entity names or the values they report, to which radars work, or to the cross-app contract.

### Internal

- Tests now pin the check that keeps the approach beep quiet for a vehicle reported more than 10 m to the side: its limit on either side of the bike, that cars in the neighbouring lanes still beep, and that a rejection is logged.

## v1.6.3 - 2026-09-24

### Fix

- **With an eBike, the app stops trusting its data once Bosch Flow stops sending it.** The app takes your speed and whether you are climbing from Flow. When Flow went quiet mid-ride, the app kept using the last values it had for as long as the silence lasted: a bike that had been stopped still counted as stopped, which kept the approach beeps quiet, a bike that had been moving still counted as moving, which kept the urgent cue shut, and a climb stayed a climb. Those values now lapse 3 s after Flow's last update, and the app goes back to the speed the radar reports, as it does for a rider with no eBike. If your radar does not report your speed, that leaves no speed at all while Flow is quiet, so the urgent cue cannot sound until Flow resumes. Flow normally updates several times a second; in 5 of the developer's 80 ride logs with eBike data it went quiet for more than 3 s, once for over 42 s. Replaying 211 recorded ride logs gave each one the same count of every alert as before.
- **A second radar drop during a pause gets its own alert.** If the radar dropped and you were alerted, then it came back and dropped again while alerts were paused, the second drop inherited the first one's alert count and timing, and could stay silent or sound late once the pause ended. It now gets its own alerts. The same applies when the radar comes back too briefly for the app to notice.
- **A hidden overlay comes back during a call.** The app's alert sounds are off during a phone or internet call, so if another app you allowed had hidden the overlay, nothing from this app showed you the traffic behind you. The overlay now shows during a call whatever that app asked for, and hides again when the call ends. The consent screen and the Privacy screen now say so.
- **The alert volume applies as soon as you let go of the slider.** It used to reach the beeps only when the app started or the radar connected, so a change mid-ride waited for the next reconnect. A beep or volume change arriving just as the app stops can no longer crash it.
- **An alert or overlay setting changed just as the app was starting could be ignored.** The older value could stay in force until you changed a setting again or restarted the app. The newer value now applies.

### Diagnostics

- **The capture log records a call while another app has the overlay hidden.** The overlay coming back for the call and going away after it both leave a line, and the Privacy screen says so.
- **An overlay that cannot be shown is logged once, not on every frame.** The capture log gets one line each time the reason changes, so a missing permission no longer fills it.

### Compatibility

- minSdk unchanged at 31; targetSdk unchanged at 36. No change to the Home Assistant topics, entity names or the values they report, or to which radars work. The cross-app contract version is unchanged. During a call, an app's request to hide the overlay is set aside and the app is not told; it applies again when the call ends. The contract's documentation now says so.

### Internal

- Tests now pin what a pause does: no alert sounds while paused, not even the urgent cue; resuming announces a car still behind you; a drop still under way when the pause ends is announced then; and a radar that comes back during a pause, after its drop was announced, gets its "back" pulse when the pause ends. `AUDIO_DESIGN.md` now describes the pause.

## v1.6.2 - 2026-09-23

### Security

- **The Privacy screen says what the app tells your radar.** When the app connects to your rear radar, it sends the radar your phone's make and model and a fixed name for the app, as it has since 1.0.0. The Privacy screen now says so, in both languages, in its opening line and on the Bluetooth card. The front camera is sent none of this.

### UX

- **The corner setting says both things it does.** Besides holding back the all-clear while you turn, it holds back beeps mid-turn for a vehicle first seen close behind unless it is closing fast, because a turn can make a nearby vehicle look as if it is closing. Its description under Alerts now says so, and turning it off drops both. A vehicle first seen close still has to show it is closing before it beeps.
- **The Privacy screen's note on capture logs names the corner setting and says when it applies.** It referred to "turn-aware alerts", a name no screen shows, and now says the turn trace is recorded when the setting was on as your radar connected.

### Compatibility

- minSdk unchanged at 31; targetSdk unchanged at 36. No change to any alert, to the Home Assistant topics, entity names or the values they report, or to which radars work.

### Internal

- Tests now check, through the real connection sequence, that the phone's make and model reach the radar and never the front camera, and that the corner setting governs the filter for vehicles first seen close.

## v1.6.1 - 2026-09-23

### Fix

- **The app no longer thinks you are still cornering long after the corner.** It reads turns from the phone's motion sensor, and a phone on the handlebar feels every steering correction. The app counted a turn as lasting until the handlebar went still, which on the road it rarely does, so after a real corner it could stay convinced you were turning for half a minute, and once for almost three minutes. While it thinks you are turning it holds back the "road clear" chime, because a corner swings the radar off the car behind you, and it is stricter about a vehicle first seen close behind, because a turn can make a nearby vehicle look as if it is closing. Both stayed on along straight road. It now judges a turn by how far you have actually rotated one way over the last few seconds, which steering wobble cancels out, so the turn usually ends soon after the corner does. Comparing what the old version logged on twelve of the developer's commutes with the new one replayed over the same rides, the share of riding time spent "turning" fell from 26% to 11% and the longest "turn" from 173 s to 17 s, while 190 of 209 corners confirmed by GPS were still recognised, against 193 before.
- **A vehicle closing in behind you on the straight after a corner is no longer kept silent by the corner you just left.** On one of those rides a car was behind the rider on the straight after the first corner with no beep, because the app still thought they were turning, and it overtook in the next corner with no beep at all. In the replay it now beeps on that straight. The "road clear" chime is also no longer held back for minutes after a corner: on another ride it sounded two and a half minutes after the last vehicle had gone.
- **What the change costs.** A slow, sweeping bend can stop counting as a turn while you are still in it, so "road clear" can sound before that bend ends. And on those rides one vehicle that crept up to about 5 m at walking pace during a corner, then dropped back, was announced before and is not now. In the replay, a "road clear" followed within 3 s by a beep (a false all-clear) happened as often as before, but two of those are new, on straight road, where the old version was still holding the chime back.

### UX

- **The corner setting under Alerts has a clearer name.** It now reads "Hold the all-clear in corners" (was "No false all-clear in corners"), and its description says it holds the chime back while you turn.
- **One more Spanish string no longer tells you that you roll.** The warning before you share a capture log still said "rodar" (to roll) for riding; it now says "montar en bici".

### Diagnostics

- **Capture-log turn lines carry different angles.** A `# turn state=TURNING` line now records `win_deg=`, the rotation that started the turn, and a `HOLD` line `turn_deg=`, the turn's total. They replace `cum_deg=` and `total_deg=`, which added up every steering correction since the handlebar rotation last went quiet, so a 1.6.1 capture reads differently from earlier ones at those lines. The `# turn yaw` lines are unchanged.

### Compatibility

- minSdk unchanged at 31; targetSdk unchanged at 36. No change to the Home Assistant topics, entity names or the values they report, and no change to which radars work.

### Internal

- Source comments on the filter for vehicles first seen close behind now say what a turn can make look like closing speed, and that the bar for admitting one mid-turn is a margin over it rather than a bound.

## v1.6.0 - 2026-09-21

### Features

- **One screen on your next launch, saying what the radar can and cannot do.** It appears once, the first time you open this version, and not again. A tap is all it asks for. It says the app warns you about traffic behind you and cannot look behind for you, that it can miss a vehicle or warn late, that the radar link or the sound can drop without notice, that "road clear" only means the radar sees nothing, and to always look behind before you move out. The same text sits under Settings, About, Before you ride whenever you want it again. Until you have tapped it, another app asking to use your radar is refused; apps you have already allowed keep working.

### UX

- **The README gains a Known limitations section**, covering the same ground at more length: what the radar and the app can miss, dropped links and audio, alerts going quiet during a call and while you pause them, and what "road clear" does not mean.
- **The first image on the project page is now the overlay as the app itself draws it**, and the store screenshots change the same way. Nothing about the overlay itself changed.
- **Wording that described the overlay as sitting over a map or a navigation app now says "the app underneath"**, in both languages, on the overlay dimmer setting and the Privacy screen. It still draws over whatever you are running.

### Compatibility

- minSdk unchanged at 31; targetSdk unchanged at 36. No change to the Home Assistant topics, entity names or the values they report, and no change to any alert.

### Internal

- The README no longer claims to be the only radar app that draws over other apps, or to show more than the official ones.
- Unit-test runs keep Robolectric's Android jars in a cache outside the build container instead of downloading them into every fresh one, and the live-testing helper script builds through the Gradle wrapper like every other path, so its clean-install step no longer fails before it compiles.

## v1.5.1 - 2026-09-19

### Fix

- **Close passes are measured where the vehicle is actually beside you.** The clearance used to be taken from any moment after the radar started following a vehicle, and a car sitting directly behind you reads as dead centre, so a pass was often logged at a few centimetres that never happened. It is now taken only while the vehicle is within 3 m of you along the road. A pass is still recognised from far back, but one the radar stops following before the vehicle gets that close is no longer logged at all.
- **A sideways reading of exactly zero is no longer taken as a clearance.** It means either that the radar gave no answer or that the vehicle was dead behind the bike, and neither is a pass at 0.00 m. Together, on the developer's own rides, the two changes cut logged close passes from 106 to 18 and those under 0.10 m from 70 to 2, and the typical clearance rose from 0.06 m to 0.54 m.
- **The minimum clearance sent to Home Assistant follows the same two rules.** `min_lateral_clearance_m` took the narrowest sideways reading at any distance, so it kept reporting centimetres on rides whose close passes no longer did, and the two figures disagreed.
- **Turning the dashcam switch off keeps the camera you picked.** One tap on the switch used to cost you the pick. Off now means the app stops using the camera, and on brings the same one back.

### Security

- **The app only connects to read the battery of a radar or the dashcam you are using.** It used to connect to any paired accessory whose name it recognised, picked or not, read its battery, and publish it to Home Assistant if you use that. A camera you had switched off, replaced or never chosen was included. It now leaves those alone.

### Breaking

- **Home Assistant automations keyed on close passes will fire less often.** `close_pass_count`, `grazing_count` and `hgv_close_pass_count` read lower and `min_lateral_clearance_m` reads looser, for the reasons under Fix. The close-pass counter and the tightest pass in the ride history on your phone move the same way, with or without Home Assistant. The drop comes from this change, not from your setup. If an automation triggers on a threshold, check it still fires where you want.
- **`min_lateral_clearance_m` now reads Unknown on more rides.** It has no value on a ride with no usable sideways reading while a vehicle was within 3 m, and Home Assistant then shows the sensor as Unknown for that ride. The ride history on your phone shows no tightest pass for such a ride either, and rides recorded before this version keep the old, tighter figure with nothing to mark the difference.
- **A Home Assistant battery sensor for an accessory that is neither a radar nor the dashcam in use stops updating.** It keeps its last value instead of going unavailable, so it can look live when it is not. Delete that entity in Home Assistant, or pick the device as your dashcam to start the updates again.

### UX

- **With the dashcam switch off, Settings shows which camera is still saved and lets you clear it.** Clearing only makes the app stop remembering it. It stays paired in Android's Bluetooth settings.
- **A settings switch is one thing to a screen reader.** TalkBack announced the text and then a nameless switch beside it, and only the small pill took the tap. The whole row is now the switch, announced with its title and description.

### Compatibility

- minSdk unchanged at 31; targetSdk unchanged at 36. No change to the Home Assistant topics or entity names. What has changed is the numbers some of them report, and how often one has no value. The Breaking notes above say which.

### Internal

- **Every push to main now boots the stripped release build.** The automated boot check ran the debug build, which skips the step that strips unused code from a release. It now installs the stripped build, debug-signed, on an emulator and fails if the app dies in its first seconds. It cannot reach Bluetooth or the overlay, so it shows that the release starts, not that it works on a ride.
- Every Kotlin, AIDL, Python and shell file carries a licence identifier and a copyright line, checked on every push, and the grant for apps built on the radar interface now names its copyright holder.
- Dependency updates: the Kotlin Compose plugin 2.4.20, Compose 2026.09, navigation-compose 2.10.1 and Robolectric 4.17.

## v1.5.0 - 2026-09-06

### Features

- **Another app on your phone can use your radar, if you let it.** A cycling app or bike computer on the same phone can now read what your radar sees, and with a second tick on the same screen it can switch your tail light. An app you have allowed both can also hide the overlay. Nothing reaches an app until you say yes on a screen that names it, and Settings shows what you have allowed and takes it back. A hidden overlay stays hidden even when you leave that app; it comes back when the app restores it, when it stops running, or when you stop sharing. The handover happens on the device, app to app, not over the network.
- **Tell the app the ride is over.** When the radar goes quiet the app cannot tell "off because I finished" from "off because it broke", so it guessed from traffic and could sound the drop alert while you were locking up. The home screen now asks, and "I've parked" answers it. It appears only after the radar has been down about ten seconds, so a brief reconnect blip does not put it on screen. Tapping it silences the alert for the rest of the stop, so only tap it when you have actually finished.
- **Choose how far back the drop alert looks for traffic.** On a range-only radar with no eBike, that alert confirms you are still riding from traffic seen just before the link died, which on the developer's own rides left it unreachable for 39% of riding time, because the road behind was empty. Settings -> Experimental now sets that look-back under the "Drop alert without a speed reading" switch, from 30 seconds out to an hour. A longer window makes the alert reachable on empty roads and likelier to sound when you park somewhere busy, and "I've parked" is how you stop it. Only one other window has ever been measured against real rides, 45 seconds, and it more than doubled the genuine ride-ends the alert fired at. No value you can actually select above the 30-second default has been measured at all.
- **Licence names on the About and Licences screens now open the licence text**, and About has a "What's new" row that opens the release notes.

### Breaking

- **Home Assistant automations keyed on the close-pass count will fire less often.** A pass the radar never measured sideways used to be counted at a made-up clearance of 0.0 m. It is now not counted at all. Everything derived from those passes moves with it: `close_pass_count`, `close_pass_conversion_rate`, `grazing_count` and `hgv_close_pass_count` all read lower, `min_lateral_clearance_m` reads looser because the 0.0 m readings are gone, and the tightest-pass record and the closing-speed percentile are drawn from a smaller set. Nothing is wrong with your setup; the old numbers were counting passes the radar could not measure. If an automation triggers on a threshold, check it still fires where you want.
- **Your overtake count, peak closing speed and time in traffic move the other way and will read higher.** The same missing sideways reading made the ride statistics drop the whole frame rather than the one value, so a vehicle tracked that way was left out of the totals entirely. It now counts. This reaches you whether or not you use Home Assistant: the same three figures feed the ride history on your phone and the post-ride summary, as well as the `overtakes_total`, `peak_closing_kmh` and `exposure_seconds` entities. Same riding, higher numbers, and the same advice: if an automation triggers on a threshold, check it still fires where you want.

### Fix

- **False urgent warnings when the radar stopped reporting a vehicle's sideways position.** The radar sends a "no reading" value for a track it is still following. Once a vehicle came inside ten metres the app read that value as "dead behind you", enough to predict a collision with a car that was never on that line; one capture fired the urgent cue on a radar sitting indoors with nobody riding. Separately, when those readings stopped for a second or so, the app forgot what it had already worked out about that vehicle's path, so the check that vetoes a warning for a wide pass stopped applying. That was reported twice. It now holds both for as long as the radar is still reporting the vehicle. That second fix cuts both ways, and the cost is real: holding the path estimate longer also holds the veto longer, so a car measured as passing wide that then turns towards you without being measured again can have its warning withheld for up to three seconds rather than one and a half. That is the deliberate trade.
- **A ride that only just missed a post-ride summary may now get one.** The ride statistics above are what the summary notification's exposure floor is measured against, so a ride carried over it by a track that used to be dropped now qualifies. A very short ride that only cleared the floor because of one such pass may now fall short instead.
- **Every screen uses one name for the drop alert**, in both languages. It was variously the dead-radar alert, the drop sound and the dead-radar warning. In Spanish "aviso de radar" reads as a speed-camera warning, so it says "aviso de desconexión".
- **Spanish no longer tells you that you roll.** Eight strings used a verb whose subject is the vehicle, not the rider.

### Security

- **The Privacy screen no longer claims radar data goes nowhere but Home Assistant.** With app sharing it can also go to an app you have allowed, and both languages now say so, along with what that app can read and what it can change.
- **The connection log's disclosure says what it holds and that it can leave the phone.** It travels in the diagnostic report you paste into a bug report, and the crash-report disclosure said "only if you tap Share" when the same report carries it too.
- **The app declares one permission of its own and exposes a service another app can bind to.** The permission is `es.jjrh.bikeradar.permission.RADAR`. It is granted at install like any ordinary one and decides nothing by itself: an app that binds gets no data until you allow it by name.

### Diagnostics

- **The app records the drop alert sounding, and you silencing it.** Telling the app a ride is over, or dismissing the walk-away alarm, ends an alert for the rest of the stop; snoozing it holds off for two minutes. None of that survived a ride: one went to a log the app closes before the alert is due, the rest only to the system log, which a release build discards. All of it now goes to the connection log, which is always on, so a report can tell an alert you silenced from one that never fired.
- **A capture log records when a vehicle's stale path estimate is thrown away.** The estimate outlived the track history it was built from, so a log gave no sign of the moment the wide-pass veto stopped applying. A 1.5.0 capture reads differently from a 1.4.0 one at that point.

### UX

- **Sliders tell a screen reader their value, not their position.** On the new look-back setting the two are not the same thing: two thirds along its scale is ten minutes, not forty.
- **The Experimental row counts what you have switched on.** It named one toggle and nothing else, so a rider who had turned the other one on still read "All off".
- **The Privacy screen is laid out to be read.** It keeps its full text rather than bullets, because it is what you check the app against, and that had made it a wall: body text at the size of a label, headings smaller still, and subjects running together. Each subject now sits in its own card. No wording changed.

### Compatibility

- Nothing changed about which radars work. The older-radar fallback added in 1.4.0 is still unconfirmed on real hardware.
- minSdk unchanged at 31; targetSdk unchanged at 36. No change to the Home Assistant topics or entity names. The entities are the same ones; what has changed is the numbers several of them report, in both directions, and both Breaking notes above say which and which way.

### Internal

- **The cross-app interface is now something you can copy.** Six files are Apache-2.0 rather than GPL-3.0: the three `.aidl` and the three Kotlin files carrying the constants and the parcels. Together they are a complete client contract, and they reference nothing in the app behind them, so an author writing a consumer can take them as they are. Everything implementing them stays GPL-3.0-or-later. `additional-permission.txt` adds a GPL section 7 grant covering the other half of the question: an app that communicates solely through the interface is not, by virtue of that communication, a work based on this one. The README gains a section for that author.
- The Android Gradle plugin moves to 9.4.0 and navigation-compose to 2.10.0. The store-icon render now fails when it writes nothing, instead of reporting success over an empty file.
- The store listing no longer says the app requires a radar speaking the newer protocol, which stopped being true when 1.4.0 shipped the older-stream fallback, and it now says an app on your phone can ask to use your radar.

## v1.4.0 - 2026-09-01

### Features

- **Experimental support for older Varia radars.** If your radar is not a RearVue 820, this release is aimed at you. The app used to connect, find nothing it recognised, and give up, leaving the overlay empty for the whole ride. It now falls back to the older stream, with the same battery reading and reconnect handling the newer path has. You get the approach beeps, the all-clear, and overlay colours that show distance instead of speed. You do not get the urgent warning or close-pass counting, as those are exclusive to the newer protocol the 820 uses. Switching to the older stream needs no setting: an 820 never takes that path, so there is nothing to turn on or off. Nobody has confirmed it on real hardware yet, so a works or doesn't-work report is the most useful thing you can send.
- **The dead-radar sound now reaches a range-only radar.** With a Bosch eBike it works from the bike as before. Without one it fires only if the radar was still seeing traffic behind you shortly before the link died, because the radar cannot report your own speed and recent traffic is what tells the app you are still riding. On an empty road it stays silent. It is on by default and can be turned off in Settings -> Experimental, which is worth doing if it sounds after you park somewhere busy.
- **The RTL510 and older move from a flat no to range-only at best.** They were listed as not working at all. If the unit speaks the older stream over Bluetooth the app can now read it; an ANT+-only unit still cannot connect.
- **You can now record a radar that never finishes connecting.** Capture logs only started after a successful handshake, so the one case worth reporting produced no file. A new Debug switch records the connection itself: the states, the services the radar offers, and the step it stopped at. One file covers the whole retry loop, and you can share it while it is still recording. It can include your radar's model, firmware and serial number, and it keeps recording across later rides until you switch it off.
- **You can share a capture log without ending the ride.** The log being written was held back, so getting one meant stopping the service and starting again. You can now share the current one. It is flushed first, so nothing is missing from the copy.
- **Tap a device on the home screen to open its settings.** The rows already told you what was working. Now you can act on it.
- **Builds between releases say which commit they came from.** They all share a version number, so a capture log could not be traced back to one. Release builds still carry no commit, so two built from the same source stay identical.

### Security

- **Addresses are stripped from the whole diagnostic bundle now.** You are asked to paste it into a public issue, but only the settings part was being cleaned. The connection journal and the crash report both sat after that section, so a Bluetooth address in either went out untouched. Device names are not stripped and are not meant to be: they are what makes a link journal readable.
- **Raw radar replies stay out of release logs.** The handshake replies include your radar's ID. Printing them would undo the consent the setup recording asks for. Decoded values are unaffected, so a live test keeps its signal.

### Fix

- **The app stops telling you untrue things about your radar.** A radar the app heard from every second read "No signal". If you kept a spare paired, or picked your radar by hand, a streaming radar read "Not paired" and offered a Pair button. Green, which means you are covered, appeared over a range-only link that cannot raise the urgent warning. And the radar screen did not notice when you paired, though its own button is what sends you to do it.
- **Home Assistant status stops outliving the credentials that earned it.** Editing a mistyped host left the old verdict standing, so a row could still read "MQTT ready" for a server the app could no longer reach. It now resets when you save or clear credentials. The row also reports the worst of the four publish streams rather than the last one, so a battery heartbeat succeeding no longer hides a ride summary that failed.
- **The eBike row stops blaming Bosch Flow for this app's own problems.** Any eBike that was not sending data said "waiting for Flow", including when the Bluetooth permission was missing or no bike was paired. Both sent you somewhere that could not help.
- **Deleting capture logs no longer deletes the one being written.** That lost the session silently. The app kept writing to a file nothing could open.
- **A radar battery reading is checked before it is shown.** An out-of-range byte was passed straight through as a percentage.
- **The app checks twice before falling back to V1.** A stale service list could make a healthy V2 radar look like an old one, which would cost it the V2 stream until you power-cycled it. The list is re-read first, and the fallback is refused if it could not be cleared.

### UX

- **New app icon.** The BR logo has been redrawn: two separate letters instead of one joined shape, a wider B, and the radar sweep following the curve of the R. It reads more clearly at launcher size, where the old one tended to close up into a blob.
- **Every screen uses the same words for your devices.** One camera could read four different things. "No signal" on the home card, "Not seen" in Settings, "Front cam · paired" on its own row, and nothing at all on its own screen, where a coloured dot was your only clue. The radar and Home Assistant did the same. The Settings rows now answer both questions in one line: is it set up, and is it working.
- **Spanish called the eBike "Activo".** It is "Activa". The same slip was waiting in every state the camera and the eBike share, because English uses one word for both genders and nothing in the English app could show it.

### Diagnostics

- **Every connection attempt records where it stopped.** The services the device offered and the step that failed both go into the diagnostic bundle, so a report names the failing step even when no capture log was recorded. The radar and the front camera get a slot each, so a camera that never connects is nameable too.
- **The diagnostic bundle names which Home Assistant publish failed, and why.** It reports each stream separately and classifies the cause, so a report says which topic is failing rather than that something is.
- **The capture log says what a range-only stream carried**, instead of leaving you to work it out from what is missing.

### Compatibility

- **We were too optimistic about which radars get everything.** The compatibility table said the RTL515, RTL516, RVR315, RCT715 and eRTL615 should all work fully. Garmin announced per-vehicle size and side-to-side tracking as new on the RearVue 820, so those earlier radars are not expected to send that data at all. They are now listed as range-only. The RCT716 was missing from the table and has been added.
- minSdk unchanged at 31; targetSdk unchanged at 36. No change to the Home Assistant payloads or entity names.

### Internal

- CI keeps the release APK from each push to the main branch, so a hardware report can point at a named commit instead of a build from a laptop. It is debug-signed, and two of them will not install over each other.

## v1.3.0 - 2026-08-28

### Breaking

- **Directional alert audio is gone, so if you had it switched on your cues are mono again.** Both toggles have been removed from Experimental, the panning switch and the invert-left-right one nested under it, and there is nothing to change by hand. It worked, but it did nothing on a phone speaker: cues play through only one of them, so a hard left pan and a hard right pan were indistinguishable. On headphones the phone plays each cue on its own speaker as well, with the Bluetooth copy landing later, and panning turned that smear into an echo.

### Features

- **The urgent warning now judges whether a car will clear your whole bike, not just the radar.** It was vetoed on where the predicted path passed the radar, a single point on a bike about 2.5 m long, so a vehicle converging on your front wheel scored as clear and the warning was withheld. The pass is now scored across the length of the bike, and you can set the margin in Settings, default 1.5 m. Across 183 rides, measured at a 30 m alert range, this removed 16 of 100 urgent cues, 14 of them vehicles that lost the cue entirely. On the subset of those rides the replay gate covers, beep and all-clear counts were unchanged.

### Security

- **Your accessories' Bluetooth addresses stay out of release logs.** A Bluetooth address is a durable hardware identifier, and eleven log lines wrote one into the system log on release builds. The system log is not private to the app: a bug report collects it, and a bug report is a file you hand to someone else. Addresses are now withheld on release builds, and device names still print at most of those lines, so a log you share is still readable.

### Fix

- **The app no longer dies in the background when Bluetooth permission is taken away.** The scan that watches for your accessories outlives the permission that started it, so after revoking Bluetooth access every wake killed the app. Each death was counted as a crash, which made the app look unstable and buried real crash reports. A denial now ends the batch quietly and is noted once every fifteen minutes.
- **Settings shows your coordinates on the Permissions screen too.** The location card there was drawn without the "grant or enter coordinates" alternative every other screen gives it, so if you had typed coordinates you could not read or change them from Permissions. Its wording also claimed the London fallback unconditionally, which is wrong once you have set coordinates.
- **The location card says what actually sets your sunset times.** It opened with "Skip it", so on a card where you had already granted location the London clause read as something only a decliner could reach. It now names the condition and reads the same either way. Both cards also say that coordinates you type override GPS, which they do, so coordinates entered for one trip keep driving your lights afterwards.
- **Distances read the way your language writes them.** Both metre sliders formatted their value against US conventions, so Spanish showed "1.5 m" where it writes "1,5 m". The ride-summary notification already got this right, so one screen disagreed with another about the same number.
- **The licences screen no longer overstates what it covers.** It promised the app's whole dependency tree and claimed every licence was GPL-3.0-compatible, then listed build tooling that is not in the app at all and includes a licence the FSF holds incompatible. It now covers direct dependencies, which is what it can actually list.

### UX

- **Spanish reads like Spanish.** The close-pass counter used a word that in Spain belongs to football and bullfighting; the paired badge and the eBike came out masculine where the camera and the bike are not; and several strings were simply ungrammatical, among them an intransitive verb given an object, a habitual clause sequenced with a punctual past, and a bare time adverbial. Toggle descriptions now say what the switch does rather than telling you what to do, and the LatAm and broadcast register is gone.

### Diagnostics

- **A capture log can now be placed on the clock by subtraction.** Packet lines carry wall-clock time while the sensor traces carry time since boot, and nothing in the file related the two, so putting a sensor sample on wall time meant estimating it per capture. The header now carries both clocks read at one instant. The offset holds for the rest of the file unless the phone's clock is stepped, which nothing records.
- **Capture logs record which way you turned.** Turn state was logged without direction, so a vehicle's offset could not be resolved to a side of the road. The log now carries yaw rate and cumulative yaw, at most one line every 200 ms, and the Privacy screen and README say so. Cumulative yaw is integrated steering rather than the angle of the corner, so do not read it as one.
- **The alert line names the car the app actually judged.** It reported the closest vehicle from a live setting read while the decision had been made against the frame's own snapshot, so changing your alert distance mid-ride could make one line name a car the app never considered.
- **The bench cues sound like real traffic.** Every moving car in the debug scenario declared itself as receding while its distance counted down, so the alert logic read the receding half and stayed silent: no urgent cue, no close-pass, no danger band. The parked car was never removed either, so it sat at 4 m for its whole sixteen-second life and correctly muted the traffic further behind it, which on the bench reads as deafness.

### Compatibility

- minSdk unchanged at 31; targetSdk unchanged at 36. No change to the BLE protocol or the Home Assistant payloads, so nothing that worked with v1.2.0's renamed entities needs touching again.

### Internal

- **A new report covers the licence of every library on the release classpath, not just the ones the licences screen lists.** It watches for a dependency arriving under a licence this project cannot absorb, carried in by a routine version bump nobody reads as a licensing change. Its findings are report-only, because it reads each library's own metadata over the network and a check that fails on a passing network blip gets ignored. What it does fail on is examining nothing: an unreadable list, one that does not look like this app's, or a run that reached no metadata at all. A check that looked at nothing must never read as a clean one.
- The Gradle version is now written in one place instead of nine, so a from-source build cannot use a version no gate ran. The Spanish store listing has its own icon, its screenshot no longer names the camera after its own label, and the store shots are refreshed against the current screens. The keyword scan no longer fails on dependency bumps that cannot see the repository's secrets. Dead instrumentation-test declarations are gone. Test coverage was added for the accessory batch read on older Android versions, the build stamp inside a git worktree, and the yaw trace's actual numbers rather than their shape.

## v1.2.0 - 2026-08-16

### Breaking

- **The Home Assistant MQTT topics have been renamed, so anything that triggers on a raw topic needs repointing by hand.** They move from `varia/...` to `bikeradar/...`. The old prefix named one radar brand while the same entities also cover the front camera and every ride statistic.
- **Your entity ids keep the same naming, but each entity is re-registered, and some come back with a `_2` on the end.** On current Home Assistant releases the entity id is built from the device name, which has not changed, so the id an entity settles on is the one you already have. What does change is the hidden key Home Assistant identifies it by, so every entity is registered afresh - and where the old one still holds the id, the new one lands as `..._2` instead. Anything pointing at the original id goes dead until you delete the stale entity and rename the `_2` back. Check your battery sensors, the close-pass event, and the front light mode if you have the camera: those three publish before the app retires the old set, so they are the ones that collide.
- **The app retires the old entities for you** when a device's battery reading is first published under the new names, so you are left with one set rather than two. That is the only trigger, so a device whose battery never reports keeps its old entities until you remove them by hand. The last retained values sit on your broker under the old topics until you delete them.
- **The rebuilt entities start with no history**, and areas, icons and custom names you had set do not carry over.

### Features

- **Beep tiers now follow how close a vehicle really is.** They scored distance along your line of travel, which collapses to nothing as a car draws level, so a vehicle already passing you could climb the tiers as though it were bearing down. Tiers, and the choice of which vehicle to voice, now use true range, so traffic off to one side no longer masks a real threat and there are fewer top-tier beeps. A new threat still gets its first cue on the same frame it would have before, and the all-clear and the urgent warning are untouched - but a vehicle off to one side now reaches each tier later, or not at all if it stays wide, so its cue can start a tier lower than it used to.
- **Set your own coordinates for the light auto-mode.** Switching between daytime and night mode needs local sunrise and sunset times, and without a location it used London for everyone. You can now type coordinates instead of granting location access, from onboarding or from Settings, and they take precedence over GPS if you have granted it. They are never published to Home Assistant and never reach a log or a diagnostic report; like the rest of your settings they travel in your Android backup when you have it turned on, and in a direct phone-to-phone transfer, so they follow you to a new phone.

### Fix

- **The app no longer dies in the background when an accessory is spotted with the app closed.** The Bluetooth scan keeps running after you close the app, so every time an accessory started advertising the app was woken and killed itself. Nothing was lost while it was closed, but each death was counted as a crash, which made the app look unstable and buried real crash reports. The wake is now noted in the connection log and ignored.
- **The app no longer dies mid-ride when a cue cannot be built.** Preparing an alert's audio can fail when the phone's audio service is under strain, which is exactly the case the app is built to recover from - instead the failure killed the app. Every cue path now treats it as a failed cue and retries on rebuilt audio. The crash itself needed the experimental Directional alert audio switched on; the hardening covers every path.
- **An ordinary beep can no longer silence the urgent warning.** The imminent-impact cue shared the awareness beeps' cooldown, so a beep landing just before it suppressed the warning outright. The urgent cue is now paced on its own and cuts short any beep still sounding. Replaying 126 rides, no urgent warning disappeared and seven were added.
- **Directional audio no longer drops one ear.** At full deflection the quieter side was muted rather than turned down, on the assumption that alert audio never reaches headphones, so a rider with one earbud in could lose that side entirely. It is now floored at a fixed level instead of silenced. Directional alert audio is experimental and off unless you turn it on.
- **Cars closing on you now show the right colour.** The overlay coloured each vehicle from the raw sensor value instead of how fast it was closing, so an approaching car painted green at any speed, and the full-screen red border could only appear for traffic pulling away. Colour, border and tail length now all track closing speed. The beeps were never affected.
- **Re-pairing your radar brings it back.** If you removed and re-paired the radar in Bluetooth settings - which is what the app's own notification tells you to do - it could stay disconnected for the rest of the session, leaving you with no radar and no alerts. The app now recognises the re-paired radar, including when pairing gives it a new address, and clears the prompt once the link is back.
- **A radar dropout no longer invents distance.** Ride distance was filled in across a gap the radar never saw, adding kilometres nobody rode and understating alerts per km by the same factor. One ride could also be written to your history twice.
- **Screens stop claiming a device is connected when it isn't.** The Settings screens judged "Connected" from a battery reading that could be hours old, and kept that verdict while left open - including for the first few seconds after unlocking your phone.
- **The permissions row stops contradicting itself.** It read "All granted" over numbers that said otherwise, and counted permissions that need action against a different total.
- **Home Assistant status is honest on every screen.** A never-configured install showed "MQTT ready" with a green dot on the main screen while Settings said "Not configured". Saved credentials on their own read as "Connected" before anything had been published, so a wrong URL or token looked healthy until the first ride edge tried to use it. And a configured server that could not be reached read "Connection issue" in the Settings list while the Home Assistant screen headed it "Not configured" and told you to enter credentials you had already entered.
- **The battery chip follows the threshold you set.** It was fixed at 10 and 20 per cent, so raising the threshold left the chip neutral while the overlay marked the device low.
- **In Spanish, the camera reads as feminine.** Its status shared a set of strings with the radar on the main and Settings screens, so it came out masculine in every state.
- **The Home Assistant screen stops listing entity ids it was guessing.** It showed a fixed list of example ids, one of them for an entity the app has never published, so pasting one into an automation matched nothing and reported no error. The app cannot know the ids - Home Assistant builds them - so the screen now points you at where the real ones live instead.

### Security

- **Clearing your Home Assistant configuration now really clears it.** Credentials stored in the older format survived a clear, and could be restored silently afterwards, resuming publishing to a server you had disconnected. This fixes clearing from now on; if you cleared your configuration on an earlier version, clear it once more after updating to remove what was left behind.
- **A spoofed device name can no longer reach the connect path.** The scan that looks for your radar matched on the advertised name alone, so anything in Bluetooth range could present that name and be remembered for later. It now has to be a device you have paired as well.
- **A device name cannot forge entries in the connection log.** Names go into the connection record the Debug screen shows, and a name containing a line break could split or fake entries in it. Control characters are now replaced with spaces as the entry is written.
- **Your location stays out of logs.** Approximate coordinates were written to the system log on release builds, which put them in any bug report you shared.

### Diagnostics

- **Capture logs say which build wrote them.** The header now carries the app version and build type, so a ride can be tied to the release that recorded it instead of guessed from when the app was installed.
- **Hear the alert cues on the bench.** The radar-reconnect cue only fires after a long mid-ride dropout, which cannot be staged safely, so there was no way to check it sounds different from the others. The Debug screen can now play each cue on demand.

### Internal

- **The shipped app is now checked by CI, not just compiled.** Every other gate builds the unshrunk variant, so nothing covered the shrinking step that runs on the release you install. A new gate reads the packaged app and fails the build if one of the settings it stores by name, or publishes to Home Assistant by name, has lost that name. It reads the app rather than running it, so it replaces none of the on-device testing. Build tools are pinned to the version CI installs rather than left to a default.
- Kotlin is now scanned by CodeQL on every push to the main branch and weekly, which needed a real compile: the buildless mode skips every Kotlin file and reports a green scan of nothing. The coverage report was widened, and the per-change coverage gate now covers changed lines inside Compose screens too. A new check reports when a README or store screenshot is no longer a copy of any current rendered screen. The release keyword scan moved into repository secrets.

## v1.1.0 - 2026-07-17

### Features

- **Ghost beeps are gone for everyone.** The filter that silences close-car beeps from radar ghosts - objects first seen right behind you that never actually approach - has finished its road trial and is now always on, so its Experimental toggle is gone. Real cars keep their beeps: anything that starts closing gets its cue at the current tier, and the urgent warning and all-clear are never affected.

### Fix

- **No more urgent warnings from cars in the next lane while you wait at a light.** At close range the pass prediction could run out of usable data exactly when it mattered; the urgent warning now also checks where the vehicle sits laterally at fire time, so a car clearly off to your side no longer triggers it. A car genuinely bearing down on you from behind still does.
- **Powering the bike on indoors no longer sets off the radar-loss beeps.** The mid-ride radar-drop warning now requires the bike to have actually been moving recently, not merely unlocked, so switching the bike on in the garage before fitting the radar stays silent - and a genuine mid-ride drop still sounds.

## v1.0.1 - 2026-07-11

### Compatibility

- **F-Droid-ready listing.** Added the 512 px listing icon that F-Droid and other fastlane-based stores read straight from the repository. No changes to the app itself.

## v1.0.0 - 2026-07-10

### Compatibility

- **First stable release.** After nineteen alpha builds the app is feature-complete and has ridden every commute for months, so it moves to 1.0. It is tested on a Garmin Varia RearVue 820; the rest of the Varia radar family is expected to work but unconfirmed, and a works-or-doesn't report on the issue tracker is genuinely useful.

### UX

- Redrew the app icon as a crisp vector with a transparent background, and lightened dim caption text so it stays readable in direct sunlight.

### Internal

- The radar handshake now identifies the phone by its real make and model instead of a fixed value. Added an architecture map and a device-compatibility matrix, split the onboarding and main screens into per-topic files, and refreshed the Gradle and CI toolchain.

## v0.14.0-alpha - 2026-07-09

### Features

- **Move to a new phone without redoing your setup.** Backups are now on: your settings and Home Assistant login travel to a new phone through Android's encrypted cloud backup and the transfer wizard, both protected by your screen lock (cloud backup is refused on a phone with no lock, so that promise is never false). The radar re-pairs once on the new phone, as Bluetooth bonds belong to the system.
- **The end-of-ride summary now tells you what needs attention.** After a ride the notification leads with anything worth acting on - radar, dashcam, or eBike batteries due for a charge, alert sounds that failed to play, an unclean mid-ride restart - and the same list appears as a card at the top of the main screen, so a notification swiped away by mistake is still there in the app. Each item has an X to dismiss it; anything still true next ride comes back. Low-battery warnings no longer interrupt you mid-ride - they wait for the summary.
- **The dead-radar warning now protects radar-only riders too.** The audio cue for a radar that drops mid-ride used to need a Bosch eBike link to confirm you were still riding, so a rider without one got silence at the exact moment an empty overlay looks like a clear road. It now also confirms from the radar's own recent motion, and works with the screen off. A deliberate power-off at the end of a ride stays silent.
- **Every alert cue is easier to hear at speed and over music.** Equipment cues (radar drop, battery, reconnect) moved to a pitch that cuts through wind and tyre noise, the close-pass beeps gained distinct rhythms, the urgent warning now looms as it fires, and every cue briefly lifts its own volume above whatever media is playing, then restores it.
- **The corner all-clear hold is now on by default.** The turn-aware hold that stops a false "road clear" mid-corner - shipped experimental last release - is on for everyone after a week of commutes confirmed it, and now lives in Settings -> Alerts. Warning beeps are never held back.
- **Quieter close-pass beeps from radar ghosts (experimental).** A new Settings -> Experimental toggle silences the close-range triple that roadside clutter and turn-swept objects sometimes trigger, until a track shows real closing speed. Beep audio only; the all-clear, urgent cue, and overlay are untouched.
- **Set your radar's mount offset during onboarding.** The off-centre-radar slider added last release now also appears as a setup step, so new riders line their targets up from the start.

### Reliability

- **Rides survive a crash or a system kill.** Ride records used to live in memory until the post-ride summary, so a mid-ride crash restarted from zero and a kill during the post-ride wait erased the finished ride. A crash-safe checkpoint now keeps the latest ride state and flushes it into history on the next start.
- **The app recovers after a Bluetooth stack restart.** A mid-ride Bluetooth crash or toggle used to leave "reconnecting" on screen forever with rear awareness gone until you restarted the app. It now watches the adapter and re-registers the scan and both links automatically when Bluetooth returns.
- **Alert audio heals itself.** An audio-server restart mid-ride used to silently kill every cue for the rest of the session, and the log wrongly recorded them as heard. Failed cues now rebuild the audio path and retry, and the ride log records a cue only if it actually sounded.
- **Your alarm volume is restored after a crash during the walk-away alarm.** The alarm forces full volume for its tone; a crash mid-tone used to leave the phone's next wake-up alarm at maximum. The saved level is now restored on the next start.
- **A Bluetooth drop during connect no longer crashes the app.** A disconnect that raced the handshake could kill the process; it now aborts cleanly like any other failed operation.

### Fix

- **Fewer false urgent warnings.** The imminent-impact cue no longer fires for cars passing in a parallel lane or strung out in a platoon, and it holds its veto even on a frame where the radar briefly loses the car's sideways position.
- **The dead-radar cue stops repeating on a parked bike.** Parking inside the cue's activity window used to leave it sounding forever, since a parked radar never reconnects. A locked bike now silences it, and it caps its repeats.
- **Alerts stay silent during internet calls.** Cue suppression during a call now covers VoIP and app calls, not just the phone network.
- **"Restarted mid-ride" only shows for a real mid-ride crash.** It no longer fires after a reinstall or force-stop between rides, and it clears once reported.

### Compatibility

- minSdk unchanged at 31; targetSdk unchanged at 36. No change to the BLE protocol or the Home Assistant payloads.
- Backups are now enabled so setup can move to a new phone; this needed the stored Home Assistant credentials to move from a device-bound key into the app's private storage (same practical protection). An in-place upgrade migrates automatically; ride history and capture logs are never backed up, and the radar re-pairs once on a new phone.
- One new permission (a bounded wake lock) lets the dead-radar cue fire promptly with the screen off; it is disclosed on the Privacy screen.

### Internal

- Recovery wiring (the crash checkpoint and Bluetooth-adapter recovery) extracted into tested coordinators and driven end-to-end in the service smoke test, with the diff-coverage gate now a mandatory pre-push step. Unit tests run across parallel JVMs, cutting the full run from about three minutes to twenty seconds. Snapshot goldens render with the status-dot pulse frozen for determinism. Plus a Troubleshooting/FAQ section, an audio-design doc, and the usual CI and provenance-scan refreshes.

## v0.13.0-alpha - 2026-07-02

### Features

- **Tell the app where your radar sits, and targets line up.** A radar mounted off the bike's centreline reports every car skewed to one side - a car dead behind you rendered off-axis on the overlay. A new slider in Settings -> Radar sets how far off-centre the unit sits (up to 20 cm each side) and every target shifts back into the bike's frame. Behind-distance and alerting are unaffected; a centred radar keeps the default of 0 and nothing changes.
- **The forgot-to-lock reminder now reaches a watch in Do Not Disturb.** The wrist buzz used to be swallowed by the watch's DND. It now fires as an alarm-class buzz, the same way the walk-away alarm already does, and a new row under the reminder toggle (Settings -> eBike) shows whether the channel is allowed through DND and jumps straight to the system setting to grant it. Bosch eBike riders only.
- **No false "road clear" through corners (experimental).** Cornering sweeps the radar's rear cone off a car following you, so mid-turn the app used to chime "road clear" and then re-alert seconds later when the same car reappeared. With the new toggle on, the all-clear waits out the turn plus the moment a follower needs to come round after you - sized by its distance and your speed, not a fixed timer. A car that never reappears genuinely turned off, and the all-clear then arrives as normal. Warning beeps are never held back. Off by default in Settings -> Experimental while road evidence accumulates.

### Fix

- **The all-clear no longer sounds while a car is still behind you.** A follower pacing you at your own speed was internally classed as parked traffic and dropped from the alert set - and the all-clear chimed as if the road were empty. The all-clear now watches raw radar presence: any car physically behind and in range holds it, whatever its classification or track id, and it still fires once the car actually leaves. A delayed all-clear beats a false one.
- **The "bike unlocked" banner no longer lingers on a just-locked bike.** Locking the bike drops its Bluetooth link, which made the lock reading go stale and the dead-radar banner claim the bike was still unlocked for minutes. A locked reading now sticks; only a genuinely stale "unlocked" keeps the warning up.

### Compatibility

- minSdk unchanged at 31; targetSdk unchanged at 36. No change to the BLE protocol or the Home Assistant payloads. The turn-aware all-clear is opt-in; everything else applies without setup or migration.

### Internal

- CI now runs static analysis, unit tests, and the emulator boot-smoke in parallel and caches Robolectric's SDK jars, cutting a push's wall-clock time.

## v0.12.0-alpha - 2026-06-24

### Features

- **The urgent warning now fires sooner on a fast approach.** The imminent-impact tone - the distinct one, not the ordinary close-pass beeps - used to wait until a closing vehicle was about two seconds from you while you were stopped or crawling. It now warns at about three seconds: earlier on a fast closer, with more time to react. The cue sounds exactly the same; only the timing moved. A cyclist's evasive options (stop, step aside, brace) are slower than a braking driver's, so the extra lead matters. Validated against 105 recorded rides and confirmed useful on the road.

### Reliability

- **Alert timing and reconnect no longer drift if the phone's clock jumps.** The walk-away alarm, the radar-drop warning, in-ride cue spacing, the ride-distance count, and the dashcam battery probe now run off a steady clock instead of wall-clock time, so an automatic time correction or a manual clock change mid-ride can't stretch, skip, or mistime any of them.
- **Faster eBike reconnect.** The Bosch eBike live-data link now shares the same reconnect backoff as the radar and camera, re-linking sooner after a brief drop. eBike only; nothing changes without one.

### Power

- **The overlay stops repainting when nothing has changed.** The radar strip used to redraw on every radar frame even when the picture was identical; it now repaints only when something visible actually changes, trimming per-frame work across a whole ride.

### UX

- **Spanish: the front camera is now consistently "cámara delantera".** A copy pass unified the term across the app.

### Compatibility

- minSdk unchanged at 31; targetSdk unchanged at 36. No change to the BLE protocol or the Home Assistant payloads.
- The urgent cue fires a little sooner on a fast approach - a threshold change with the same tone. No new setting and no migration. Tested clean on Android 17 (API 37).

### Internal

- A large test-coverage round: the overlay's threat-colour and geometry math extracted into tested pure functions, fake-GATT driving tests for the radar, camera, and eBike links, raised coverage floors, and a per-change diff-coverage CI gate. The build now strips the dependency-info blob for F-Droid reproducible builds. Plus the usual CI, dependency, and documentation refreshes.

## v0.11.0-alpha - 2026-06-13

### Features

- **A dead-radar warning on the overlay.** When the rear radar drops mid-ride, the overlay strip goes blank - which reads like clear road. After about 10 seconds down, an amber "Rear radar disconnected" warning now marks the rear blind and clears the instant the radar returns. It's the only dead-radar signal a radar-only rider gets, and it's bounded so it can't sit on screen forever: a 30-second cap, with an opt-in "keep it on until the radar reconnects" toggle in Settings -> Alerts, and it stays hidden on a bench test where no traffic was ever seen. With a Bosch eBike it instead reads "Rear radar disconnected but bike unlocked" while the bike is unlocked, doubling as a forgot-to-lock hint.
- **A quiet post-ride summary, no Home Assistant needed.** When the radar has been silent for three minutes, the app posts a quiet notification recapping the ride - overtakes, close passes, distance, alerts per km, and the tightest pass - and a paired watch shows it too. This used to exist only as a Home Assistant sensor. A bench connect that wasn't really a ride stays silent.
- **Close passes are now counted on the phone, with a ride history - no Home Assistant needed.** The home-screen count, and the close-pass detection behind it, used to switch on only when Home Assistant was configured - so a rider without HA saw a permanent zero. Detection now runs whenever you turn on close-pass counting in Settings -> Alerts, and tapping the close-pass card opens a new Ride history screen with a per-ride log: distance, overtakes, close passes, and how close and how fast the closest passes came. It all stays on the phone - no location, no route - and Home Assistant, if you use it, is just an extra place the same data is sent.
- **Urgent warning now fires when you're moving slowly, not only when stopped.** The imminent-impact tone used to arm only once you were essentially stopped, so a vehicle bearing down as you slowed into a junction got ordinary beeps until standstill. It now also arms at or below 15 km/h, with a higher closing-speed bar on the moving path so a normal overtake at walking pace doesn't trip it. Validated against 105 recorded rides. On by default, in Settings -> Alerts.
- **Forgot-to-lock wrist reminder (Bosch eBike).** Walk away from the bike while it's still unlocked and out of radar range, and your watch buzzes once - the walk-away alarm stays silent when the bike is unlocked, so this covers that gap. eBike only, on by default, toggle in Settings -> eBike. The app can't lock the bike for you, so it's a reminder only.
- **Pin a radar the app doesn't recognise by name.** Settings -> Radar now lists any paired Bluetooth device under "My radar isn't listed", so a rear unit whose name the app's matcher doesn't recognise can still be selected and tracked.

### Fix

- **Home Assistant picks up new credentials without an app restart.** Saving a new HA URL or token mid-session used to leave close-pass and front-light-mode publishes failing silently until you restarted the app. They now switch to the new credentials immediately.

### Diagnostics

- **Crashes are now visible without a computer.** If the app crashes it flushes the last of the capture log to disk first, keeps a running count of unclean restarts so a silent crash-or-kill loop becomes noticeable, and lists crash reports on the Debug screen with share and delete. The diagnostic bundle includes the newest report; the Privacy screen discloses that crash reports are stored on the phone.
- **An always-on connection log for both Bluetooth links.** The app now keeps a small record of when the radar and front camera connect, drop, or fail to connect - on the Debug screen and in the copy-diagnostic bundle. Unlike the opt-in capture log it is always on and survives across rides, so a "why didn't it reconnect yesterday?" question has an answer. Device names and times only; no ride data, no location.

### Compatibility

- minSdk unchanged at 31; targetSdk unchanged at 36. No change to the BLE protocol.
- **Home Assistant ride-summary sensor is now per-ride.** It reports the current ride's numbers and resets on a new ride, instead of a running total since the service started. Existing subscribers keep working; the values just reset per ride. No topic or schema change.
- Two alert behaviours default on: the urgent cue now also fires below 15 km/h (turn off in Settings -> Alerts), and the overlay shows a dead-radar warning when the rear radar drops. Riders without Home Assistant will also now see real close-pass counts where the card previously stayed at zero - turn close-pass counting on in Settings -> Alerts. No migration needed.

### Internal

- The branch-coverage gate now holds every safety decider to its floor by wildcard, instead of a hand-maintained list that silently exempted deciders added after it was written. The radar/camera name-matching heuristic is centralised in one place; it was duplicated across several screens that could drift apart.
- Continued splitting the foreground service into single-responsibility, unit-tested coordinators (the rear-radar and front-camera links, one-shot battery reads, the walk-away alarm, notifications, the shared reconnect backoff), with no behaviour change. A guarded service-shutdown path and a corpus-replay test gate for alert-behaviour changes were added.
- A hardware-compatibility issue template and a code of conduct were added, fastlane store metadata (en + es) and an Obtainium install section landed, and the Privacy screen now discloses the on-phone ride history and connection log. Plus the usual test and documentation refreshes.

## v0.10.0-alpha - 2026-06-07

### Features

- **Bike Radar ya está disponible en español.** Está totalmente traducido: si tu teléfono está en español, se muestra en español automáticamente. Para usar solo esta app en español con el teléfono en otro idioma, usa los ajustes de idioma por aplicación de Android (13 o posterior).

  The app is now fully translated to Spanish: a Spanish-language phone shows it in Spanish automatically, or use Android 13+'s per-app language setting to run just this app in Spanish. The text lives entirely in Android string resources, so adding another language is a `values-<code>/strings.xml` translation with no code changes - see `CONTRIBUTING.md`.

### UX

- **Tighter wording across the app.** A copy pass trimmed Settings and status text to say what you get rather than how it works.

### Diagnostics

- **Uncaught crashes are recorded to app-private storage.** If the app ever crashes, the stack trace is written to a local file so a bug report can say what happened instead of losing it. The handler installs once per process and chains the platform default, so nothing else is suppressed.

### Reliability

- **The dashcam battery probe backs off when the camera is off.** It no longer retries on a fixed cadence against a dashcam that isn't broadcasting, which was waking the Bluetooth stack needlessly and contending with the radar link.

### Compatibility

- minSdk unchanged at 31; targetSdk unchanged at 36.
- No change to the Home Assistant payloads or the BLE protocol.

### Internal

- Continued splitting the foreground service into focused, unit-tested coordinators (capture-log lifecycle, Home Assistant publishing, notification channels, the known-device cache), with no change to behaviour. Plus the usual test-coverage, CI, and documentation refreshes.

## v0.9.0-alpha - 2026-06-02

### Features

- **The rear radar's tail light now follows sunset like the front light does.** On every connect the radar tail light switches to your configured day mode before sunset and your configured night mode after, using your local sunrise/sunset, with a one-shot switch scheduled for dusk or dawn during the ride. Set both modes in the consolidated Settings -> Light auto-mode screen; it's independent of the front-light auto-mode and off unless you turn it on.
- **More of your eBike's data is read from Bosch Flow.** On top of the speed, cadence, rider power, battery and odometer added last release, the app now also decodes motor power, assist mode, and wheel circumference, plus the bike's lock and wheel-at-rest state. Still strictly read-only; nothing is written to the bike. Needs a Bosch Smart System eBike with Flow running; without one, nothing changes.
- **Your radar is now pinned to this bike by address.** If you have more than one Varia bonded - a second bike, a spare unit - the app could previously stream from whichever one answered first. It now remembers this bike's radar by its Bluetooth address and won't connect to a different one, even if both are in range. A new Settings -> Connections -> Radar screen shows the linked radar, its battery, and a "Pair a different radar" action when you do want to switch.
- **Close-pass beeps escalate immediately when a pass gets more dangerous.** The beep cooldown that prevents cacophony used to hold even when a vehicle moved into a closer, more urgent tier. Now a tier increase beeps straight away, so a fast-closing overtake isn't muted by a cooldown started for a gentler one.
- **A single beep when the rear radar reconnects after dropping.** After the app warns you the radar link died mid-ride, silence is ambiguous - back, or still gone? One short acknowledgement beep on reconnect restores silence's meaning. It only fires if a drop was actually announced first.
- **Alarm-rate metrics in the ride-end Home Assistant summary.** If you publish to Home Assistant, the end-of-ride summary now includes alerts-per-km and alerts-per-hour-of-ride (close-pass alarm cues only), so you can chart how noisy your alerts are over time. Publish-only, post-ride; no in-ride change.

### UX

- **Settings reorganised around how often you touch things.** The front and rear light controls are merged into one Light auto-mode screen, and the Settings home is grouped into Ride / Connections / System with a Quick Status card showing radar and camera battery at a glance. Most-changed settings sit at the top; one-time setup at the bottom.
- **Manage your capture logs from the Debug screen.** Each saved log now has a delete button, and there's a "Delete all" with a confirmation, so you can clear the ride-tracking-grade logs off your phone without reinstalling. The currently-recording log is always kept.

### Security

- **Capture logging is now off by default.** The per-ride log (radar packets, BLE traffic, eBike telemetry with exact timing) is no longer written unless you opt in on the Debug screen. Existing behaviour for people who want it is one toggle away; everyone else stops generating ride-tracking-grade files silently.
- **Your location no longer reaches the system log.** The front-light auto-mode used to write your coarse GPS fix (to ~1 km) into Android's logcat, which other apps with the right permission could read. It now logs only whether a fix was used, never the coordinates.
- **Capture-log storage hardened.** Log retention and the file-share scope were tightened so the share sheet exposes only the logs, not the rest of the app's files.

### Fix

- **Close-pass beeps survive a momentary radar blip.** A single dropped radar frame could reset a tracked vehicle and silence its beep. A stable track now keeps going across one missing frame.
- **The close-pass counter can't lose a count.** Concurrent updates to the overtake tally are now atomic, so a close pass is never dropped from the count or the Home Assistant summary.

### Reliability

- **Reconnect attempts no longer thunder together.** The radar, camera, and eBike reconnect loops now jitter their backoff so they don't retry in lockstep and overload the phone's Bluetooth stack after a multi-device dropout.
- **The screenshot capture no longer crashes the service on an early exit.** A foreground-service start-contract edge that could kill the app mid-capture is fixed.
- **Saved capture logs take far less space.** A ride's capture log is now gzip-compressed when it's finalised (`.log.gz`), and older uncompressed logs are migrated opportunistically, so the on-phone footprint is much smaller. Only relevant if you've turned capture logging on.

### Diagnostics

- **Near-miss logging for the radar-drop and eBike-freshness gates.** When the radar drops but a cue is held back (or the eBike snapshot has gone stale), the app records why to the capture log, so the freshness thresholds can be tuned from real rides.
- **Debug toggle to log unmapped eBike status fields.** Helps pin the remaining Bosch Flow status object IDs from a real ride; off by default, dev-only.

### Compatibility

- minSdk unchanged at 31; targetSdk unchanged at 36.
- The two new ride-summary metrics (alerts-per-km, alerts-per-hour-of-ride) are additive fields on the existing Home Assistant ride-summary payload and appear as two auto-discovered entities; existing subscribers keep working unchanged.

### Internal

- Extracted the overlay pipeline and the radar-link state cluster out of the foreground service, and routed the front-camera light auto-mode through the same shared, unit-tested decider as the radar light. Plus the usual test, screenshot, and doc refreshes.

## v0.8.0-alpha - 2026-05-26

### Features

- **Live eBike data on the home screen.** If you have a Bosch Smart System eBike paired and the Bosch Flow app running on the same phone, the app now reads your bike's speed, cadence, rider power, battery charge, and odometer while you ride. A status row shows Live (green) or Waiting for Flow (amber). A new Settings -> eBike screen has the on/off toggle, the connection state, and a one-tap Open Bosch Flow shortcut. Read-only: nothing is written to the bike. Default on if you said you own a Bosch eBike during onboarding; without the eBike the rest of the app works the same as before.
- **Dedicated eBike step in onboarding.** Pairing your Bosch eBike now has its own onboarding card and a top-level Settings -> eBike screen, instead of being buried in the Experimental panel. The card shows Live / Waiting for Flow / Bosch Flow not installed at a glance, with an Install / Open / "Receiving data" button that adapts to what's needed next.
- **Close-pass beeps keep firing when you're grinding up a hill.** If you have a Bosch eBike paired: rider power at 250 W or more sustained for 30 seconds flips you into a "climbing" state, which keeps close-pass beeps firing even when you're moving slowly. Before, the stationary-rider gate could silence alerts at 5 km/h on a climb, exactly when you're most exposed to overtaking traffic. Without an eBike the existing behaviour is unchanged.
- **Beep cooldown adapts to how fast you're going.** Below 15 km/h the gap between beeps doubles so traffic hovering at a tier boundary doesn't cause a flapping-beep cacophony. Above 25 km/h the gap halves so you get re-warned within the shorter reaction window. Urgent-impact beeps for an imminent threat are unaffected and still fire at the base rate. Uses eBike wheel speed if you have one paired, otherwise the radar's own bike-speed reading.
- **In-ride beep when the radar's battery hits critical.** The rear radar is your only rear-traffic awareness, so a critical radar battery is the one battery state that earns an in-ride sound. Fires once when the radar drops below 10%, then no more than once every 2 minutes while it stays critical. Radar only (never the dashcam). A 520 Hz slow two-tone that sounds nothing like the threat beeps or the all-clear, so you won't confuse it. All other battery warnings still wait for the ride summary.
- **Low-battery heads-up at connect.** A single low-battery beep per device (radar and dashcam) at connect time if either is below the warning threshold, capped at once per 30 minutes. Gives you a chance to top up the charge before heading out instead of finding out mid-commute.
- **Directional alert audio is louder on the threat's side.** The experimental directional cue used to nudge the quiet side by about 3 dB - too subtle to tell apart on phone speakers six or seven inches apart. The pan is now full: the opposite channel goes silent. Still experimental, still default off, found under Settings -> Experimental.

### UX

- **Overlay battery and dashcam icons are bigger and easier to glance at.** The bottom-row camera icon and battery labels were 22dp and 11dp, too small to read at arm's length on a moving bike. Now 28dp and 14dp, with a slightly larger low-battery dot. Still at the bottom of the overlay so they can't compete with live threats for your attention.
- **Onboarding buttons are now easy to hit with gloves on.** Device-row actions, Test connection, Open Flow, Pick device, and the selected-device pill were between 36 and 40dp tall. All now meet Android's recommended 48dp minimum.
- **The overlay works with TalkBack.** Screen readers used to skip the radar overlay entirely. It now announces what's on screen: clear road, vehicle count and nearest distance, and active warnings. The wordmark in the corner no longer makes TalkBack falsely announce "double-tap to activate" for a non-existent action.
- **"Front light" renamed to "Dashcam light" in Settings.** This setting was always controlling the dashcam's built-in light, not your bike's primary front light. The new label matches what the app already calls the device and won't be mistaken for your real bike light. Settings rows, headers, and the light-fail notification all updated; the behaviour is unchanged.
- **Privacy screen now lists every Home Assistant entity the app can publish to.** The in-app Privacy notice and the per-step onboarding summaries name everything the app can push to your HA instance: radar and dashcam batteries, dashcam-light mode, the close-pass event entity, and the end-of-ride summary (distance, close-pass count, closing speeds, lateral clearances). The Permissions screen now also explains why the app asks for coarse location, and warns that dashcam-picker screenshots include whatever else is on screen.
- **Experimental row subtitle now lists everything you've turned on.** It used to mention only the precog toggle, so turning on directional panning still showed "All off" - making it look like the setting hadn't taken effect. Both toggles are now summarised.
- **Licences screen cleanup.** Removed a Security Crypto entry that named a library the app doesn't actually use.

### Fix

- **Close-pass beeps no longer go silent after a radar reconnect.** Until this release, the first time the radar dropped and reconnected mid-ride, every close-pass beep stopped working until you restarted the app. Fixed.
- **No more "beep, clear, beep" flapping at the edge of the alert range.** A car sitting right at the edge of the close-pass distance could trigger a beep, fire a premature all-clear, then beep again when the radar briefly lost it. The all-clear now waits a full second of empty road before firing, and it's cancelled the moment a vehicle reappears.
- **Directional panning no longer crashes the app on Android 16.** On Android 16, the panning code was hitting an Android API change that crashed the foreground service mid-beep. The phone would then fail to restart the service and the app would be stuck until reboot. Fixed at the source so panning is safe on every supported Android version.
- **Bosch eBike pairing instructions and "Open Flow" both work properly now.** The in-app pairing guidance referenced an old Flow menu path; it now matches what your bike actually shows (Components -> Add new device -> Accessories). The phone now identifies itself by name during pairing so you can pick the right device, and "Open Flow" reliably opens Bosch Flow instead of falling back to the Play Store.
- **Walk-away alarm now uses your phone's alarm tone.** The bundled alarm sound had a licence that's incompatible with this app's GPL licence and couldn't ship. The alarm path now plays whatever you've set as your alarm tone, still at maximum alarm volume so it still cuts through. Only the sound itself changes.
- **End-of-ride summary sensors no longer break Home Assistant.** When a ride had no close-pass data, the summary entities were being rejected by HA instead of showing as Unknown. Existing entities recover on the first publish after upgrade.

### Security

- **Closed an adb-only debug entry point against peer apps.** A receiver used for scenario replay and synthetic-frame injection during development was exposed to other apps on the phone whenever you had developer mode unlocked. It's no longer reachable from other apps. Adb access from your computer is unaffected.
- **Home Assistant token is no longer baked into release APKs.** If you built a release APK yourself with a token configured in `local.properties`, that token was embedded in the APK as readable text. Release and onboarding-test APKs are now built without any embedded token; only debug builds keep the convenience seeding. If you installed a release APK from a previous tag and entered your HA token through the in-app settings screen, you're unaffected; rebuild and reinstall if you want to drop any embedded copy from your own build.

### Compatibility

- **minSdk unchanged at 31; targetSdk unchanged at 36.** No devices left behind.
- **The app now asks for coarse location through the standard Android prompt.** Previous releases declared the permission but never asked, so existing installs stayed denied and the dashcam light's sunrise/sunset auto-mode silently fell back to London times. Onboarding and Settings -> Permissions now prompt for it, and the Dashcam light screen shows an inline grant prompt if auto-mode is on but location is denied. Optional: the London fallback still works if you skip it.
- **eBike toggle setting carried over transparently.** The internal name for the eBike on/off toggle changed in this release; your existing setting is preserved automatically. No action needed and no settings reset.
- **New Home Assistant MQTT topic when the eBike feature is on.** Ride-start and ride-end events publish to `varia/ride/edge` (plus a retained `varia/ride/edge/last`). HA subscribers and dashboards will see new traffic; existing topics are unchanged. If the eBike feature is off, nothing is published to the new topic.
- **Release APK is dramatically smaller (~7 MB, down from tens of MB).** Release builds now strip dead code and unused icons. No action needed; install over the top and everything works the same.
- **Internal compatibility tweaks for older and newer Android versions.** A few internal calls (debug overlay foreground-service typing on Android 12-13, the radar Bluetooth setup write and the walk-away vibration call on Android 13 and up) were updated to match the right Android API for the version they run on. No rider-visible change.

### Diagnostics

- **Capture log records every cue that actually sounded.** A new line in the capture log marks each beep, all-clear, urgent-impact, and radar-critical cue at the point it was actually played - after the phone-call mute check - so a post-ride log shows what you actually heard, not just what the decider intended. Makes wrong-time-beep reports traceable from the log alone.

### Internal

- **Screenshot suite migrated from Paparazzi to Roborazzi.** Paparazzi 2.0.0-SNAPSHOT's layoutlib loader failed on cold-cache JVMs, so the snapshot tests had been excluded from `testDebugUnitTest` and never ran in CI; regressions only surfaced on a manual local record. Roborazzi 1.63.0 renders via Robolectric Native Graphics, which works cold-cache; the 71 goldens now verify inside `testDebugUnitTest` and in CI. Compose tests use the `captureRoboImage` lambda; the detached overlay view draws to a bitmap.
- **Coverage gated with a ratchet on JaCoCo's on-the-fly agent.** AGP's offline `enableUnitTestCoverage` cannot see classes loaded through Robolectric's sandbox classloader and silently reports 0%, so the project switched to the on-the-fly agent with `isIncludeNoLocationClasses = true`. `:app:jacocoCoverageVerification` now wires into CI and `/qc` with a project LINE floor of 0.55 and a 0.93 BRANCH floor on the safety-critical deciders. A `doFirst` guard fails the gate if the class tree or exec data is empty so a hollow pass cannot wave untested code through.
- **ktlint wired into CI with an empty baseline.** `:app:ktlintCheck` runs on every push under the `intellij_idea` style declared in `.editorconfig`; the codebase was reformatted in one sweep and the baseline kept empty so any new finding is a hard failure. `:app:ktlintFormat` autofixes most issues.
- **Test coverage expanded across the ride-critical surface.** New JVM unit tests cover the GATT op-queue and handshake, the battery-scan match-and-forward gate, the eBike disconnect and pairing edges, the connect-time day / night light decision, `LocationCache`'s permission gate, `AndroidKeyStoreCryptor`'s decrypt-guard contract, `Prefs` clamps and Flow emissions, the protocol decoders + UUID wire contract, `AlertDecider`'s reachable branches, event-to-cue mapping, the HA HTTP publish / ping / probe paths and credentials property setters, the state buses, and the dashcam-light Compose screen with auto-mode on.
- **Privacy disclosure fail-fast tests.** A `DataDisclosure` anchor in `HaClient` plus `scripts/privacy-disclosure-check.sh` (also wired into `/qc`) break the build if the privacy screen drifts from the actual MQTT egress or the manifest permission set.
- **Pure-function extractions to lift logic into the JVM tier.** The stereo interleave used by the panner, the eBike disconnect and pairing edges, and the eBike connection-trust decision moved out of service / coroutine context into pure functions with their own tests. Audio panning now mixes into pre-built stereo buckets and drops `setStereoVolume`. No behavioural change; coverage that previously needed instrumentation now runs as plain unit tests.
- **`scripts/dev` warm-daemon wrapper.** A persistent build container brought up via `scripts/dev up` keeps the Gradle and Kotlin daemons warm across invocations; a typical `gradle` call drops from ~2 s to ~0.4 s. Configuration cache, build cache, and parallel execution are enabled across the build. `scripts/dev gradle ...` transparently falls back to the one-shot Docker pattern when the container is not up.
- **Channel-neutral naming across the eBike code path.** Classes, prefs keys, capture-log markers, broadcast intent actions, and KDoc match the read-only GATT-client design. Internal-only rename; no externally visible behaviour change.
- **Overlay micro-perf cleanups.** The overlay collect loop no longer re-reads `SharedPreferences` ~6x a frame or samples the phone-battery sticky broadcast on every 2 s tick; a `PrefsSnapshot` kept fresh by a `prefs.flow` collector replaces both, and the battery is read at most once per 60 s. The `dp()` helper caches display density instead of resolving it per call. The capture log flushes on a 1 s timer rather than per line.
- **AGENTS.md refreshed for new contributors.** New sections document the Roborazzi screenshot-test patterns, the JaCoCo on-the-fly rationale and coverage floors, the eBike / Flow connection-trust gotchas, the `<queries>` manifest entry that keeps Open Flow working on Android 11+, the IEC 60601-1-8 conceptual framing for the alert-audio design, and the three-tier quality-gate flow (pre-commit hook -> `/qc` -> `/release-review`).
- **Repository hygiene additions.** GitHub issue and PR templates, a `SECURITY.md` policy, and the full GPL-3.0 license text shipped at the repo root. The provenance keyword-scan in CI was narrowed to phrases that would genuinely leak how the protocol was obtained.
- **README and screenshot grid refreshed for v0.8.0.** New Features section, eBike Settings shot added at slot 06, and the visibly-changed shots re-captured against the current build.

## v0.7.1-alpha - 2026-05-19

### Fix

- **Front-light auto-mode now uses the rider's actual location for sunrise / sunset.** The v0.6.0 release notes said the day-to-night transition was computed from the rider's location; the code actually had London's coordinates hardcoded (51.5074, -0.1278), so a rider in Madrid, Berlin, or anywhere east or west of London got the front light switching at the wrong time. This release reads `ACCESS_COARSE_LOCATION` once per ride session (triggered by the first BLE handshake of either the radar or the front camera, gated by a 60-minute staleness cache so quick stop-and-go reconnects do not pile up reads), feeds the lat / lon to the sunrise / sunset calculation, and uses the device's current time zone rather than Europe/London for the date arithmetic. City-block accuracy is sufficient for this calculation: a 10 km position error shifts the computed sunrise by about one minute, so `COARSE` rather than `FINE` is the appropriate permission grade. If the permission is denied the auto-mode falls back to London-hardcoded behaviour and a log line records the fallback - same outcome as the prior release, but now visible rather than silent.
- **Close-pass beeps now request audio focus and survive phone calls.** The close-pass beeper previously made no audio-focus request, relying on Android's default media-ducking for `USAGE_ALARM`. On some Bluetooth routes the duck was missed, and during a phone call (which holds focus EXCLUSIVE) the beep could be silenced at the speaker with no in-app indication. This release explicitly requests `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK` for each cue, holds focus across back-to-back beeps in the same burst (re-arming the abandon timer per cue), and abandons focus after the cue plus a 50 ms safety margin so media restores cleanly. The walk-away alarm path is unchanged - it already used the stronger EXCLUSIVE flavour and is appropriate for that case.
- **First beep after a BLE reconnect lands instantly.** `AlertBeeper` was previously allocated inside the per-radar-connection overlay coroutine and was discarded on every disconnect, so the first beep after a reconnect paid AudioTrack mixer cold-start latency (a perceptible delay on the first cue, gone after warm-up). The beeper is now allocated once in the service `onCreate` and lives until `onDestroy`. Volume and panning prefs are re-read on each radar reconnect (unchanged cadence from prior releases), so the experimental Settings toggle takes effect on the next reconnect.
- **Beep cues no longer fire during phone calls.** When `AudioManager.getMode()` is `MODE_IN_CALL`, all cue variants (Beep / Clear / UrgentApproach) skip the audio path entirely. The visual overlay still fires; the call audio stays clean. Non-negotiable behaviour, no Settings toggle.

### Features

- **Directional alert audio works on phone speakers in landscape.** v0.7.0 gated panning on headphone-class routes only and kept phone speakers centred, on the assumption that mm-scale speaker separation gave no usable lateralisation. That holds in portrait, but in landscape the earpiece (top of phone) and bottom-main are ~6-7 inches apart - plenty of stereo width for a directional cue. The app now reads display rotation and pans on the built-in speaker too: ROTATION_90 (USB-right) uses the same gain pair as headphones; ROTATION_270 (USB-left, flipped landscape) swaps the pair to compensate for the HAL's fixed audio-L-to-earpiece mapping. Portrait (ROTATION_0 / ROTATION_180) falls through to mono. Unknown routes also fall through to mono. Pinned by an exhaustive route-x-rotation-x-invert test matrix in `AlertBeeperPanTest`.

### Internal

- AudioTrack state changes and the `requestAudioFocus` call now run on a dedicated single-thread executor inside `AlertBeeper` rather than on the main coroutine dispatcher. Eliminates a small (5-30 ms) jitter window where overlay re-layout or Compose recomposition could delay an alert onset. Test executor injection added to the constructor so the eight new Robolectric tests run inline.
- Release workflow now defaults every tag to pre-release until the app exits alpha; the prior dash-based detection (e.g. `v0.5.0-alpha` auto-flagged, `v0.7.0` not) is removed.

### Compatibility

- minSdk unchanged at 31; targetSdk unchanged at 36. No prefs migration; the new `ACCESS_COARSE_LOCATION` permission stays denied on existing installs until the rider grants it via Android Settings -> Apps -> BikeRadar -> Permissions. The hoisted `AlertBeeper` changes the lifecycle of an internal object, no externally visible API surface.

## v0.7.0 - 2026-05-18

### Features

- **Experimental directional alert audio.** Saves the rider a head-check on every alert: a beep arriving in the left ear means the threat is on the left. Pans Beep and UrgentApproach cues to the threat's lateral side via stereo gain, gated on a headphone-class output route (BT, BLE, wired, USB, hearing aid); phone speakers stay centred because mm-scale separation gives no usable lateralisation. A sub-row inverts L/R as a safety valve for mislabelled buds. Default off, behind a Settings -> Experimental toggle.
- **Earlier urgent warning via TTC.** The proximity-only gate fired at sub-1.2 s time-to-collision - well below the 2.8-4 s reaction window automotive forward-collision-warning systems use - leaving a stopped rider no time to react when a vehicle is closing fast at a junction. Added a second fire condition: TTC <= 2 s AND closing >= 6 m/s AND distance <= alert max. At 6 m/s closing this catches the same threats the proximity gate caught at 6 m, but earlier in the encounter (12 m / TTC 2 s). The 6 m/s closing floor mirrors the proximity gate's quantum-strict bound and filters slow-queue traffic merging into a stopped rider.

### UX

- **Closest-only beep model.** Beep cues describe the closest threat only. Same-tier new entries and lower-tier overtake re-acks are silent; per-track hysteresis stops intra-tier distance flap from re-firing. Cuts urban-traffic cacophony substantially.
- **Urgent fires within the reaction window.** The 2 s stationary-suppress dwell previously silenced the urgent tone during a rider's reaction window when decelerating into a junction with a closing vehicle (TTC at the imminent gate is sub-2 s). The override now uses a 500 ms mini-dwell - long enough to absorb radar speed noise, short enough that urgent fires within TTC. The 2 s dwell still gates ordinary-Beep suppression so rolling stops at junctions don't silence routine alerts.
- **Urgent repeats while threat held.** Removed the per-track latch that was silencing sustained held-imminent conditions. The override now fires every cooldown while the gate holds.

### Reliability

- **Walk-away alarm state machine.** Replaced the one-way `dashcamSeenSinceRadarOff` latch with a discrete IDLE / ARMED / BLANK intent-state machine. ARMED on radar disconnect, BLANK once the dashcam has been silent past the freshness window. BLANK only re-arms via radar power-on, not via dashcam advert - fixes a camera-on-before-radar moment firing the bike-ring alarm minutes after the previous ride.
- **Close-pass HA event entity.** Removed a `value_template` from the retained MQTT discovery payload that rendered every event to a bare string, causing HA's MQTT-event integration to drop the event with "No valid JSON event payload detected". The published event JSON already carries a top-level `event_type` matching the discovery's `event_types`, so no template is needed. The new APK overwrites the broken retained discovery on first publish.
- **Close-pass logging for slow and large vehicles.** Junction close-passes (rider braking with a vehicle still closing in the flank) and trucks during the first ~10 s of approach now log. Three connected changes: low-confidence radar returns (what trucks read as on initial acquisition) now map to CAR not BIKE; dropped the 4.25 m/s rider-speed floor in ClosePassDetector; dropped the unused BIKE vehicle size.

### Diagnostics

- **Decoder emits speedMs at native 0.5 m/s quantum.** The V2 decoder previously rounded byte[7] to Int, throwing away the radar's half-LSB. `Vehicle.speedMs` is now Float end-to-end so future trajectory-derived features (deceleration, dwell-time gates) get the full quantum. Safety-critical gates fire byte-for-byte the same at the integer thresholds; the only behavioural tightening is at the 1.0 m/s parked-vehicle cutoff, where a target at real 1.5 m/s closing is no longer flagged as parked.
- **Capture-log instrumentation.** WalkAway logs IDLE / ARMED / BLANK transitions; the alert path logs every non-None event alongside the same-frame closest in-front in-range vehicle. Lets one capture log follow the decision path of any WalkAway or AlertDecider issue without a separate replay. `closing_mps` field now emits Float.

### Internal

- CI bumps: `android-actions/setup-android` v4.0.1 (Node 24), `reactivecircus/android-emulator-runner` v2.37.0. Snapshot-test exclusion pattern broadened so newly-added `*SnapshotTest` classes are auto-excluded from CI without ad-hoc maintenance.

### Compatibility

- minSdk unchanged at 31; targetSdk unchanged at 36. No prefs migration; existing HA credentials and prefs carry over from v0.6.0 unchanged. The two new experimental toggles (directional alert audio + invert L/R) default off, so a rider upgrading sees the same audio behaviour until they opt in.

## v0.6.0 - 2026-05-07

### Features

- **Front-camera light auto-mode.** The app now drives a paired front-camera light: chosen mode follows sunrise / sunset times computed from the rider's location, with manual-override detection so a rider's button press doesn't fight the app's mode choice. New Settings screen exposes day-mode / night-mode pickers and the auto-mode toggle. Mode state publishes to Home Assistant as `sensor.varia_<slug>_front_mode`. Verified on firmware 5.80.

### UX

- **Overlay dimmer slider.** A new Settings -> Radar & alerts -> Overlay section gathers Visual distance and a 4-stop "Off / Light / Medium / Strong" overlay dimmer. Visual distance moved out of the Alerts section since it controls the overlay's render cutoff, not audio alerts. The dimmer multiplies the View's alpha on top of the existing per-paint alphas: "Off" (the default) preserves the prior look; lower stops dim the overlay further so an underlying map or navigation app shows through.
- **Configurable reconnect-backoff long-offline tier.** When the radar has been out of range past a user-set threshold (default 30 min), the reconnect interval relaxes to a user-set cap (default 30 s) so the BLE stack idles overnight instead of hammering GATT opens at the steady-state 8 s ceiling. New "Connection" section in Settings exposes both knobs.

### Reliability

- **Front-camera handshake more robust against spurious notifies.** The sub-mode-toggle reply matcher now requires the full `41 4d 56 18` AMV-signature-plus-opcode at bytes 8-11 (previously only byte 10 + byte 11), so a stray notification with coincidental bytes at those offsets can no longer be mistaken for the genuine reply.
- **Front-camera handshake adapted to firmware 5.80.** The 13-byte cmd-16 reply on this firmware carries no `pfxCmd` byte; the device-ID push frame the rear radar emits is absent on the camera. The handshake now terminates cleanly after the `0x18` sub-mode toggle's third reply rather than waiting indefinitely.

### Diagnostics

- **Phone-battery trace logged into per-ride capture log.** Battery level (percent), temperature (decicelsius), and charging state are sampled on every level change and on a 60 s heartbeat. Read from the cached sticky broadcast - no continuous receiver, no extra wake-ups. Cross-references with radar / dashcam / handshake events in the same log for post-ride battery analysis. `dumpsys batterystats` remains authoritative for per-uid mAh attribution.

### Internal

- **Paparazzi golden coverage expanded from 4 to 13 UI surfaces / 46 snapshot variants.** Onboarding (permissions, pairing, HA), main screen chrome, dashcam picker, debug screen, all settings sub-screens. Each surface gains a stateless `internal` leaf (`SettingsRadarContent`, `MainScreenContent`, `DashcamPickerContent`, etc.) called from the snapshot test with stub state; production bodies forward to the leaves with no behaviour change.
- New JVM unit tests: `BleHandshakeReplyMatchTest`, `ReconnectBackoffTest`, `PhoneBatteryLogTest`, `OverlayDimLabelTest`, plus camera-light encoder and notify-parser tests.
- `/qc` skill updated: the UX reviewer now visually inspects every added or modified Paparazzi PNG in the diff before passing.

### Compatibility

- No migration. SharedPreferences, paired devices, HA credentials, and overlay positioning unchanged. New prefs (`overlay_opacity`, `radar_long_offline_threshold_min`, `radar_long_offline_cap_sec`, `auto_light_mode_enabled`, `camera_light_day_mode`, `camera_light_night_mode`) default to values that preserve prior behaviour.

## v0.5.1-alpha - 2026-05-04

### UX

- **Onboarding now asks whether you use Home Assistant before showing fields.** The HA step opens with a "Do you use Home Assistant?" chooser. Yes reveals the URL/token fields with a "Using HA" pill above them; No shows a Skipped card with a one-tap revert; the chooser stays put until you pick. Existing installs with saved credentials skip the chooser and land directly on the fields.
- **Onboarding polish across permissions, pairing, and dashcam picker.** Swipe-back returns to the previous onboarding step instead of exiting. Step 1 drops a duplicate granted-permission chip and re-labels the overlay badge from Optional to Recommended. Step 3's dashcam picker opens directly from the unanswered card and writes ownership on save, replacing a confusing two-tap flow; bonded radars hide the Open Bluetooth settings button; unbonded radars get a return-from-Settings cue.

### Reliability

- The forgotten-dashcam alert (the alarm that fires when the radar shuts off but the dashcam is still broadcasting from the bike) is now reliably loud. The alert plays on the system alarm channel, so a phone whose alarm volume is set low for sleep no longer produces a near-silent tone. While the tone plays, the app forces the alarm volume to its maximum and restores the prior level when the alert ends. If the OS denies the volume change (e.g. under Do Not Disturb), the tone still plays at the current level.

### Compatibility

- No migration needed. SharedPreferences, paired devices, HA credentials, and overlay positioning are unchanged. A new `ha_intent` preference defaults to "unset"; existing installs with saved HA credentials are treated as opted-in and skip the new chooser. The forgotten-dashcam alert temporarily forces the system alarm volume to maximum while the tone plays and restores the prior level when it ends.

### Internal

- `HaStepSnapshotTest` excluded from `:app:testDebugUnitTest` alongside `RadarOverlayViewTest`, restoring the green build on cold-cache JVMs (CI included). Both Paparazzi tests run via `:app:verifyPaparazziDebug` locally; the exclusion can drop when Paparazzi alpha05 ships.
- Paparazzi screenshot goldens added for the four HA onboarding step branches (unset chooser, Yes empty fields, Yes prefilled, No skipped).

## v0.5.0-alpha - 2026-05-03

### Features

- **Live close-pass count on the home screen.** The stats card now shows the actual count of close-pass events for the current ride instead of a permanent zero. Resets when the service starts.
- **Per-ride summary published to Home Assistant.** Ten new MQTT-discovery sensors per radar device - HA derives the entity IDs from the display names: `overtakes`, `close_passes`, `grazing_passes`, `hgv_close_passes`, `peak_closing_speed`, `closing_speed_p90`, `tightest_clearance`, `distance_ridden`, `time_with_traffic`, `close_pass_conversion_rate` (each prefixed `sensor.varia_<slug>_`). A `tightest_pass` JSON attribute carries the worst-pass-of-the-ride record (timestamp, side, vehicle size, clearance, closing speed). Auto-discovers under the same HA device card as the existing battery and close-pass entities; vanilla HA + MQTT integration is enough, no YAML required. Published every 60 s when state changes; sensors flip to `unavailable` ten minutes past the last update. Measurement-class fields (peak closing, p90, tightest clearance) report `unknown` until the first relevant observation lands, instead of a misleading 0.

### Reliability

- Handshake aborts early when the GATT service list is incomplete instead of silently completing without unlocking the V2 frame stream.
- Radar state bus is cleared in the `connectAndRun` finally block, eliminating a window where stale vehicle data persisted through reconnect backoff.
- Close-pass event and `/last` retained topic publish concurrently rather than back-to-back, halving HA round-trip on every event.
- `BatteryStateBus` updates use atomic `MutableStateFlow.update`; concurrent battery readings can no longer drop each other.
- `walkAwaySnoozeJob` switched to `AtomicReference` so cancel-then-replace is atomic across notification action handlers and GATT-callback threads.
- Overlay teardown reorders `removeView` before nulling the service-level refs; `addView` failures now log to logcat as well as the capture log.
- DebugScreen pauses radar-state log collection when off-screen.
- BLE dashcam reader tightens GATT close idempotency; dashcam ticker idles after 15 minutes of radar disconnect.

### Internal

- JVM test suite expanded to 288 Robolectric tests. New coverage: service and activity boot smoke; all 13 Compose screens composed synchronously; gate-matrix tests for `BootReceiver`, `InternalControlReceiver`, and `RemoteControlReceiver`; `HaClient` short-circuit guards; pipeline replay through decoder -> detector -> accumulator; `HaCredentials` round-trip.
- `HaCredentials` crypto extracted to a `Cryptor` interface (`AndroidKeyStoreCryptor` in production, `InMemoryCryptor` in tests). Removes the requirement for a real AndroidKeyStore in JVM tests.
- 11 Paparazzi screenshot tests for `RadarOverlayView`. Goldens cover: empty, single vehicle, close-approach danger border, multiple vehicles, mixed sizes, alongside-stationary hollow outline, battery-low badge, dashcam-missing/dropped icons, scenario replay label, and alert threshold line. No device required. Run locally with `:app:verifyPaparazziDebug` before pushing UI changes; CI runs the Robolectric suite only (Paparazzi's pre-release layoutlib loader is too unreliable on cold-cache JVMs).
- Build upgraded to Java 21 (required for Paparazzi 2.x layoutlib rendering engine).
- `targetSdk` bumped from 35 to 36 (Android 16). Robolectric pinned to SDK 35 via `app/src/test/resources/robolectric.properties` because Robolectric 4.14's SDK 36 runtime ships incomplete shadows.

### Compatibility

- No migration. SharedPreferences, paired devices, HA credentials, overlay positioning, and the existing battery + close-pass MQTT topics are unchanged. The new ride-summary entities appear automatically in HA on first publish.

## v0.4.1-alpha - 2026-05-02

### Stability

- The radar reconnects reliably after `adb install -r` (or any process replacement) without needing a Bluetooth power-cycle. The previous build left a stack-side GATT intention orphaned across process death and triple-opened on every fresh service start.

### Power

- Overlay redraws use a single shared `RectF` instead of allocating four per frame.
- Status dots no longer pulse on screens where state is already conveyed by colour or label.
- Active BLE kickstart scan only runs when the device cache is empty.
- `CONNECTION_PRIORITY_LOW_POWER` requested once the V2 stream is established.
- HA close-pass publishes hop to `Dispatchers.IO` immediately.
- MainScreen recomposition cadence halved (5 s wall-clock tick).
- HA HTTP timeouts trimmed to 3 s.

### Internal

- UI files renamed: the `*Next` suffix is gone; six primitives that collide with `androidx.compose.material3` (Card, Chip, Slider, Toggle, OutlinedButton, SegmentedControl) take the existing `Br` prefix.
- New `tools/bike-radar-test.sh` helper for live-testing via ADB.

### Compatibility

- No migration. SharedPreferences, paired devices, HA credentials, and overlay positioning unchanged.

## v0.4.0-alpha - 2026-05-01

### Security

- HA bearer token is no longer sent in cleartext to non-LAN hosts. HTTPS is required outside RFC1918, loopback, IPv6 unique-local, link-local, and `.local` / `.lan` hostnames.
- New **Clear HA configuration** button removes stored credentials.
- Pause and walk-away receiver actions moved off the exported broadcast surface; peer apps can no longer silently pause the overlay or dismiss the walk-away alarm.
- Build pipeline hardened: third-party GitHub Actions pinned to commit SHAs with weekly Dependabot upgrades, and CI write permissions narrowed to the release job.
- Dashcam MAC and display name redacted in the diagnostic bundle.
- Background BLE scans only trigger device reads on radars or dashcams already paired through Android Settings; stray peer apps cannot provoke unwanted GATT activity against unrelated devices.
- One-time share warning before sending a capture log: the log includes per-packet timestamps that can reconstruct ride timing.
- Radar decoder hardened against malformed input via fuzz tests (60 000 random byte arrays plus edge-shape and reset-mid-stream variants).

### UX

- Distinct **Bluetooth is off** state on the app's main screen with a "Turn on Bluetooth" prompt, separate from **Radar not paired**.
- Settings button moved to the bottom of the main screen.
- Two-column layout in landscape: status + close-passes on the left, system card + Settings on the right.
- Tighter copy on HA URL refusal and Bluetooth-state messages.

### Compatibility

- No migration steps. The HA close-pass MQTT payload still publishes `closing_speed_kmh` and `rider_speed_kmh`, the Settings slider stays in km/h, and stored preferences are unchanged. Internally the decoder switched from km/h to m/s; alert and close-pass thresholds were re-expressed at exact equivalents so alerting fires on the same radar readings as v0.3.0-alpha.

## v0.3.0-alpha - 2026-04-29

### UX

- Walk-away alarm is audible and bypasses Do Not Disturb, with a Settings toggle under Dashcam.
- Walk-away alert auto-dismisses when the dashcam comes back online.
- Removed the V1 UI surface; only V2 radars are supported.
- Cleaner empty state on the close-pass card.

### Stability

- Periodic screenshots no longer die on screen rotation.
- Walk-away alarm no longer blocked by a mis-counted radar idle time.
- Dashcam glyph refresh runs independently of radar state.
- Home Assistant HTTP connections kept alive across publishes.
- Overlay redraws skip identical states to reduce CPU.

## Earlier releases

v0.2.0-alpha and earlier are not retroactively documented in this file; see the release notes on GitHub.
