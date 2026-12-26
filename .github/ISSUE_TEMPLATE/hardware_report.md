---
name: Hardware compatibility report
about: Tell us how the app behaves with your radar, camera/light or eBike
title: 'Hardware: '
labels: hardware
assignees: ''
---

<!-- Works or doesn't - both reports are valuable. The compatibility
     matrix is built from these.
     You can write this in English or Spanish. / Puedes escribir en inglés o en español. -->

## Hardware

- Device type: rear radar / front camera-light / eBike
- Brand and model:
- Firmware version (from the vendor app, if available):
- Bluetooth name as shown in Android's Bluetooth settings (if a word in it has
  four or more digits, replace them with #, as they can be the serial number):

## What works

- [ ] Pairs in Android Bluetooth settings
- [ ] Appears under Settings -> Radar (or the dashcam picker)
- [ ] Connects (home screen shows Live)
- [ ] Vehicles appear on the overlay
- [ ] Alerts sound
- [ ] Battery level shows
- [ ] Light mode switching works (if it has a light)

## What doesn't

Describe anything that misbehaves, and roughly when (on connect, mid-ride,
after a drop...).

## Environment

The problem report at the end carries these. Fill them in only on an app
version without Report a problem.

- App version (Settings -> About):
- Android version and phone model:

## If the home screen says Radar not paired

If Android's Bluetooth settings list the radar as paired but the home
screen says **Radar not paired**, the app does not recognise its name.
First open Settings -> Radar, tap **Already paired your radar?** and
choose it from the list. Until you do, the app does not try to connect
to it, so neither the problem report nor a capture log below has anything
to show.

## Capture log (optional, the most useful thing you can attach)

A short capture of the device connecting is usually enough to add
support or diagnose a decode problem. Long-press the "Bike Radar"
wordmark on the home screen three times to unlock Developer options.
Then, in Settings -> Debug, enable **Write capture logs**, power-cycle the
device so it reconnects, wait a minute, and Share the newest log from
the same screen. Capture logs record exact packet timing, so they
reveal when you rode. They record no location or account data, but your
turns and speeds together can suggest where you rode.

**For a rear radar only:** if it pairs but never shows as connected,
also enable **Record connection setup** next to it before the
power-cycle. The log then starts as the app begins connecting, whether or
not it finds the radar, and shows each connection step and where it
stopped; without it, a radar that never connects produces no log at all.
The switch will not help diagnose a camera/light or an eBike, so leave it
off for those.

That log also holds your radar's model, firmware and serial number, and
it keeps recording across later rides until you turn the switch off, so
it can cover a full ride. Anything attached here is publicly visible:
only attach it if you are comfortable with that.

After the radar has tried for a minute, open the Debug screen. The newest
log in the list is marked as still recording; tap **Share** next to it and
send it as it stands. You do not have to stop anything first.

Turn **Record connection setup** back off once you are done. It keeps
recording across later rides otherwise, and the log holds your radar's
serial number.

## Problem report

In the app, open Settings -> About -> Report a problem and tap **Copy
report**. Do it soon after the device has connected, or tried to. It holds
what the last connection attempt found and the newest lines of the
connection log. For a radar, the log also notes if the radar marks its
readings in a way the app does not expect. The screen shows the whole
report before you copy it. Device names are replaced by [radar],
[camera] or [device]. Times are counted back from the newest line, so a
reader can tell roughly when you rode.

On an app version without Report a problem (Settings -> About has no
such row), unlock Developer options as above and, soon after the device
has connected or tried to, tap **Copy diagnostic bundle** in Settings ->
Debug and paste that here instead. It contains device names and ride
times, but no location. A word in a device name with four or more
digits, often its serial number, is masked with #. If the app has
crashed, the crash report in it can include your Home Assistant address.
Issues here are public, so read the bundle, and take out anything you
want to keep private, before you paste it.

Paste the report, or the bundle, below this line.
