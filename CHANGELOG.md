# Changelog

## v1.17.0 - 2026-12-08

This release is about Home Assistant. The ride summary no longer comes back after Home Assistant restarts. With eBike data on, Home Assistant can also show whether your eBike is unlocked, or locked or switched off.

### With Home Assistant set up

- **A ride summary that stays put**
  - After Home Assistant restarted, the ride summary sensors showed your last ride again for ten minutes. They no longer do.
- **Your eBike's lock state**
  - With eBike data on and Bosch Flow running, a Bike Radar eBike device appears once the phone hears the bike. Its Lock state sensor reads Unlocked, or Locked or off, with the time the phone first heard it.
  - Locked and switched off look the same to the phone, so the sensor cannot tell them apart.
  - After you switch the bike on, the sensor can stay on Locked or off for a while. On the developer's bike that lasted up to about a minute and a half. Before acting on Locked or off, have an automation wait about two minutes.
  - The phone hears the bike only nearby, and the sensor shows the last state it heard. If Home Assistant cannot take it, the app tries again, including the next time it starts.
  - Turning eBike data off deletes the state kept on the phone and asks Home Assistant to remove the sensor.
  - The Privacy screen lists the lock state among what goes to Home Assistant. It also says the phone keeps the last one heard, with or without Home Assistant, in English, Spanish and Polish.
- **Easier to set up, tidier devices**
  - A token pasted with a line break or hidden spaces now works, including one already saved.
  - New devices in Home Assistant show no maker or model, rather than one shared by all.

### After installing this version

- Devices already in Home Assistant keep the maker and model they showed before.
- A radar you no longer use can still show its last ride after Home Assistant restarts. Delete its device in Home Assistant to stop it.

### For developers

- The ride summary moved to `bikeradar/<radar>/ride_summary/state` and is no longer retained. Anything reading it straight from MQTT needs the new topic.
- The lock state is on `bikeradar/ebike/lock`, retained, as JSON with `state` (`Unlocked` or `Locked or off`) and `since`, an ISO 8601 UTC time.

## v1.16.1 - 2026-12-08

This release is mostly for radars that report distance only. On those, one car is no longer drawn or beeped for twice as it gets close, some cars that went unannounced now beep, and the ride's vehicle count includes cars it used to leave out. With Home Assistant set up, the Privacy screen now lists each detail sent for a close pass.

### While you ride

- **Steadier beeps on a radar that reports distance only**
  - Recorded rides showed one car sometimes drawn twice as it got close, with the extra copy left behind for up to two seconds and a second beep for the same car. The app now keeps it as one car.
  - A car that came along soon after another had left could go unannounced, as if it were the same car. Now it gets its own beeps, and a car the radar drops for more than two seconds can be announced again when it reappears.
  - Without eBike data, when the closest car vanished right beside you, the next car behind got no beep if it had already had one. That car now gets the beeps for its own distance a few seconds later.

### After your ride

- **A fuller vehicle count on a radar that reports distance only**
  - Recorded rides showed the ride's vehicle count leaving some cars out. They are counted now, so counts run higher than on earlier rides, in ride history and in Home Assistant. A car out of the radar's sight for more than two seconds counts again when it is back.

### With Home Assistant set up

- **Clearer about close passes**
  - The Privacy screen names the "Count close passes" setting and lists each detail sent to Home Assistant for a close pass, in English, Spanish and Polish.

### For developers

- The Debug screen's Replay and Synthetic scenarios and its sound previews no longer reach the ride: no doubled sounds with a radar connected, and nothing in the ride's statistics, close passes or Home Assistant. Switching from Synthetic to Replay keeps the Debug overlay open.
- The Synthetic scenario's demo dashcam stays in memory for the run, so the app closing mid-run leaves your dashcam settings as they were. If an earlier version closed during a run, the app clears the demo dashcam it left and asks again whether you have a dashcam.

## v1.16.0 - 2026-12-07

Ride history now shows each ride's urgent warnings and how often the radar disconnected, and the home screen tells you when Android's battery setting can stop the app mid-ride. On a radar that reports distance only, some vehicles that were never shown or beeped for now are. Most of the rest stops double taps acting twice and smooths out Bluetooth edge cases you are unlikely to have met.

### After your ride

- **More from your ride history**
  - From now on, each ride also counts its urgent warnings and radar disconnections. Tap the line to see the warnings, each with how far behind the radar placed the vehicle, how fast it was closing, your speed, and whether a call kept it silent.
  - With large text, counts, distances and a ride's start and end times wrap more neatly, without splitting a number from its word or a time in two.

### Around the app

- **Taps that land once**
  - A quick double tap moves you one screen, not two, and no longer picks something in a list or dialog the first tap opened, or presses what sits under a dialog the first tap closed. The same goes for the question another app asks before using your radar.
  - For a moment after a screen appears or the app comes back to the front, taps are ignored.
- **Quicker screens**
  - Screens change faster when you move between them.

### When your radar or dashcam connects

- **Steadier connections**
  - A radar, dashcam or eBike that stops answering while its connection is being set up gets a fresh try after a minute, rather than waiting for the connection to drop.
  - When the app drops a radar that has gone silent and the phone does not confirm the disconnect, the app shows the radar as disconnected and starts reconnecting within a few seconds.
  - If Android refuses a Bluetooth request, the app carries on: the radar keeps sending, and a dashcam connects again.
  - With a dashcam, after Bluetooth is turned off and on, the dusk and dawn light switch still works and the walk-away alarm still counts the dashcam as connected.
  - Dashcam battery checks finish sooner and close their Bluetooth connection as soon as they end.

### In setup and Settings

- **Setup in a better order**
  - Setup now asks about Home Assistant after the radar position, so the optional steps come last. "Not for me" moves on in one tap.
- **Easier with TalkBack and a keyboard**
  - With TalkBack, each setup step's title is a heading and is announced when the step changes, buttons in setup and rows in Settings are read as buttons, and each slider reads its name and value once.
  - With TalkBack or the arrow keys, the Mount offset slider moves one notch at a time.

### While you ride

- **More vehicles heard on a radar that reports distance only**
  - Recorded rides showed the app never drew or beeped for some vehicles. They are now drawn and beeped for like any other.

### On the home screen

- **A warning about Android's battery setting**
  - If Android's battery setting for Bike Radar can stop the app during a ride, the home screen says so, with a button to App info. The note goes away once the setting lets the app run.

### With Home Assistant set up

- **Safer with an unusual token**
  - If your token contains a character that cannot be sent in a request, such as a line break, sending to Home Assistant fails without closing the app, and the token stays out of crash reports.

### If you report a bug

- The connection log notes when a connection setup goes unanswered and when the phone does not confirm a disconnect, and names the error when Android refuses a Bluetooth request.
- The hardware report form asks for the diagnostic bundle.

### For developers

- Debug builds no longer take Home Assistant credentials from `local.properties`. Enter them in the app; a debug install keeps them across reinstalls.
- CI replays a recorded stream from a radar that reports distance only, and drives the radar connection against a simulated radar.
- Every dialog goes through one wrapper, and a source check keeps raw Material dialogs out of the rest of the code.

## v1.15.1 - 2026-12-05

A small release, mostly smoothing out edge cases you are unlikely to have met. With Home Assistant set up, battery levels now stay on the phone while alerts are paused. With TalkBack, the list of apps allowed to use your radar says which app each Stop sharing button is for.

### When you pause alerts

- **Battery levels pause too**
  - With Home Assistant set up, no battery levels go to Home Assistant while alerts are paused. The app itself keeps showing them.

### In Settings

- **Easier with TalkBack**
  - In Apps allowed to use your radar, each Stop sharing button says which app it stops sharing with.
  - The back arrow on every Settings screen is read as a button.

### If you report a bug

- If your radar marks its readings in a way the app does not expect, the connection log says so.

### For developers

- A crash report from a debug build names the commit it was built from.
- The Bluetooth queue matches a subscribe's answer to its own characteristic.
- Replaying known devices at start, or a new pairing, no longer marks a device as seen. A scan sighting or an answer from the device still does.
- `scripts/dev` takes `DEV_DOCKER_MEMORY` to cap the build container's memory.
- The privacy check now reads the Polish text too.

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

## Earlier releases

Releases 1.9.0 and earlier are in [changelogs/archive.md](changelogs/archive.md).
