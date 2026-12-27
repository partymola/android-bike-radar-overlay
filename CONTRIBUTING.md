# Contributing

Thanks for your interest. This is a small personal project (GPL-3.0-or-later),
but translations, bug reports and protocol corrections are all welcome.

## Translations

The app's user-facing text lives in Android string resources, so translating
it needs no Android tooling - just a text editor (or the GitHub web editor) and
the language. All English strings are in the `strings*.xml` files, split by
screen, in [`app/src/main/res/values/`](app/src/main/res/values/);
[`app/src/main/res/values-es/`](app/src/main/res/values-es/)
is a worked example (Spanish).

To add a language:

1. Fork the repo.
2. Create the folder `app/src/main/res/values-<code>/`, where `<code>` is the
   Android locale qualifier - e.g. `values-fr` (French), `values-de` (German),
   `values-pt-rBR` (Brazilian Portuguese), `values-zh-rTW` (Traditional
   Chinese). Note Android uses `-r` before a region (`pt-rBR`), which differs
   from the web `pt-BR`.
3. For each `strings*.xml` file in `values/`, make one of the same name there,
   copy its `<string>` and `<plurals>` entries and translate **only the text
   between the tags**. The easiest way is to open the repo on GitHub, press
   <kbd>.</kbd> to launch the in-browser editor (github.dev), copy each file
   into the new folder, and translate in place.
4. Open a pull request.

Rules that keep a translation from crashing the app:

- **Don't touch the `name="..."` keys** - they're how the code finds each
  string. Translate values only.
- **Keep every `<xliff:g>...</xliff:g>` placeholder intact**, including the
  `%1$s` / `%1$d` inside it. These are filled in at runtime (a number, a device
  name, a time). You may move a placeholder earlier or later in the sentence if
  your language's word order needs it, but never delete, duplicate or renumber
  the `%n$` arguments - a dropped argument crashes the app, and CI rejects it.
- **`<plurals>` need the right categories for your language.** English and
  Spanish use `one` / `other`; some languages use more (`zero`, `few`, `many`).
  See the [Unicode plural rules](https://www.unicode.org/cldr/charts/latest/supplemental/language_plural_rules.html).
- **Leave brand and technical terms as-is**: Bike Radar, Bluetooth, Home
  Assistant, Bosch Flow, MQTT, eBike, GPL-3.0, and similar.
- The `app_name` is intentionally not translatable; don't add it.

What won't crash the app but makes a translation better:

- **Translate the meaning, not the words.** Say what the English says in the
  phrasing and sentence order natural to your language; it doesn't have to
  follow the English sentence by sentence.
- **Most languages run longer than English, and the shortest strings expand
  worst** - a one-word button or chip can nearly double. The tight spots are
  buttons, chips, switch labels, screen/section titles and notification titles;
  keep those as short as your language naturally allows, and drop a word the
  screen already makes obvious rather than translating it literally. Longer body
  text has room - don't cramp it. You can't tell how it renders from the XML,
  and you don't need to: if a label looks too long, say so in the pull request
  and I'll check it fits before merging.
- **Use your region's everyday register**, and make sure a word's gender matches
  what it labels on screen (a label shared by a masculine and a feminine device
  may need splitting).

What CI checks on a translation PR: the full build runs, and `lintDebug`
treats missing strings and broken format arguments as errors (`MissingTranslation`,
the `StringFormat` checks). So a PR either has every string and valid
placeholders, or it fails - there's no way to half-break the app. An edit to
the Spanish or Polish Privacy screen strings is also checked by
`scripts/privacy-disclosure-check.sh`. Reviews are
manual; PRs aren't auto-merged. A locale doesn't have to be 100% complete to be
useful, but the more complete the better.

(A hosted web translation platform may be set up later if there's demand; until
then, plain pull requests are the way.)

## Writing copy

If you're adding or editing the English text (not just translating), keep it
short and lead with what the rider gets, not how it works - it's a phone app
read mid-ride. The full set of copy principles lives in
[`WRITING_COPY.md`](WRITING_COPY.md).

The one exception is **Settings → About → Privacy**: it is a full, deliberate
disclosure, so it keeps its detail (and some required technical terms). Tidy it,
don't gut it.

## Bug reports

Settings → About → Report a problem copies a report made for a public issue:
the app version, phone, radar firmware, settings and the newest connection
log lines, with device names replaced. Paste it at the end of the issue. The
Debug screen (hidden behind a triple long-press on the app title) can write a
capture log. On an app version without Report a problem, copy the diagnostic
bundle there instead, and add your phone model, Android version and radar
firmware. Read the bundle first: issues are public, and a crash report in it
can include your Home Assistant address.

## Replaying your own rides after an alert change

A recorded ride can be replayed through the decoder and the alert code, with no
phone or radar. It compares how many of each alert a ride gives before and
after a change, not when each one sounds. It runs at alert distances of 20 m
and 30 m, with every other alert setting at its default. A ride recorded with a
radar that reports distance only gives all zeros.

1. On the Debug screen, turn on **Write capture logs**, ride, then share the
   log to your computer. Put the `.log` or `.log.gz` files in `build/rides/` in
   your checkout, with the names the app gave them. Git ignores that folder.
   Keep rides out of your commits and your pull request. A ride shows when you
   rode, and your turns and speeds can suggest where. With **Record connection
   setup** on it also holds your radar's serial number.
2. Before you change anything, build the Docker image (see
   [`README.md`](README.md#build)), start the container (`scripts/dev up`) and
   run:

   ```bash
   scripts/dev gradle :app:testDebugUnitTest --rerun --no-configuration-cache \
     --tests es.jjrh.bikeradar.CorpusReplayGate \
     -Pbikeradar.corpusDir=/workspace/build/rides
   ```

   This writes `corpus-baseline.txt` beside the rides: how many of each beep,
   urgent warning and all-clear every ride gives at each distance.
3. Make your change and run the same command. It passes if every ride gives the
   same counts. Otherwise it fails. Open
   `app/build/reports/tests/testDebugUnitTest/index.html` and follow the failed
   test: its page lists the rides that differ, with their counts before and
   after.

A ride you add later is not compared, and one you take away fails the run. After
either, delete `corpus-baseline.txt` and repeat step 2 on the unchanged code.

The path has to start with `/workspace`, where the container sees your
checkout. With a wrong path the test is skipped and the build still says it
passed, so check for a line that starts `corpus replay clean` or
`corpus baseline created`.

If you have rides to replay and your pull request changes the alerts, include
the counts before and after. Take the ride names out first: each one holds the
date and time the recording started.

## Code

- Build and test instructions are in [`README.md`](README.md) and
  [`AGENTS.md`](AGENTS.md). Builds run in Docker; tests are pure-JVM
  (Robolectric) and include Roborazzi screenshot goldens.
- Decoder/behaviour changes must add or update unit tests.
- Wire-protocol corrections belong in the companion
  [`bike-radar-docs`](https://github.com/partymola/bike-radar-docs) repo, not
  here.
- Commit subjects use conventional-commit prefixes (`feat:`, `fix:`, `ui:`,
  `test:`, `build:`, `ci:`, `docs:`, plus area scopes like `ble:`, `ha:`,
  `protocol:`).
- GPL-3.0-or-later. Don't paste in code under an incompatible licence.
- A new Kotlin, Python or shell file carries the header lines the existing
  ones do; `python3 scripts/check-licence-headers.py --fix` adds them. A
  fork made only to send changes back here keeps the app's name. If you
  publish a modified build, [`additional-terms.txt`](additional-terms.txt)
  says what to rename.
- **Six files are the exception and are Apache-2.0**: the `.aidl` definitions
  under `app/src/main/aidl/es/jjrh/bikeradar/ipc/`, plus `RadarContract.kt`,
  `RadarStateParcel.kt` and `RadarVehicleParcel.kt`. They are the cross-app
  contract, and another project has to be able to copy them whatever its own
  licence. Two things follow if you touch them. Leave the headers alone, and
  keep those files free of any reference to the rest of the app, or the
  permission stops meaning anything. A test fails on both.
- Writing an app that talks to Bike Radar rather than changing it? See
  [`additional-permission.txt`](additional-permission.txt). An app that
  communicates solely through that interface, and incorporates no other part of
  this one, does not need to be licensed under the GPL. Keep the copied files in
  the `es.jjrh.bikeradar.ipc` package: AIDL checks the interface name at run
  time, and on the listener half a mismatch throws inside your own process
  rather than reporting anything back.
