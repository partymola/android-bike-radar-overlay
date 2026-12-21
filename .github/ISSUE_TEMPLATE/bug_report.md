---
name: Bug report
about: Report a problem with the app
title: ''
labels: bug
assignees: ''
---

<!-- You can write this in English or Spanish. / Puedes escribir en inglés o en español. -->

## What happened

A clear description of the bug.

## What you expected

What you expected to happen instead.

## Steps to reproduce

1.
2.
3.

## Environment

The problem report at the end carries most of this. Fill in what it does
not, or all of it on an app version without Report a problem.

- App version (Settings -> About, or the release tag):
- Android version and phone model:
- Radar / eBike / front-camera hardware and firmware version (if relevant):
- Home Assistant integration in use? yes / no
- Sound output, if the problem is with the alerts: phone speaker / wired
  headphones / Bluetooth headset

## Capture log (optional, for decoding or alert problems)

Long-press the "Bike Radar" wordmark on the home screen three times to
unlock Developer options. Then open Settings -> Debug and enable **Write
capture logs**. Reproduce the problem on a ride, then Share the log from
the same screen (stored gzipped under
`Android/data/es.jjrh.bikeradar/files/captures/`). Capture logs record
exact packet timing, so anyone holding one can work out when you rode.
They record no location, but your turns and speeds together can suggest
where you rode. Issues here are public, so attach one only if you're
comfortable with that.

## Problem report

In the app, open Settings -> About -> Report a problem and tap **Copy
report**. The screen shows the whole report before you copy it. Device
names are replaced by [radar], [camera] or [device]. Times are counted
back from the newest line, so a reader can tell roughly when you rode.

On an app version without Report a problem (Settings -> About has no
such row), unlock Developer options as above, tap **Copy diagnostic
bundle** in Settings -> Debug and paste that here instead. It contains
device names and ride times, but no location. A word in a device name
with four or more digits, often its serial number, is masked with #. If
the app has crashed, the crash report in it can include your Home
Assistant address. Issues here are public, so read the bundle, and take
out anything you want to keep private, before you paste it.

Paste the report, or the bundle, below this line.

