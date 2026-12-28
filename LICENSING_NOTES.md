# Licensing notes

How the licensing is split, the terms added to it, and what keeps them that
way. Read it before touching a contract file, a licence header or the
README's licence section.

- **Six files are Apache-2.0**: the three `.aidl`, plus `RadarContract.kt`,
  `RadarStateParcel.kt` and `RadarVehicleParcel.kt`. Together they are a
  complete client contract; the `.aidl` alone are not, since
  `RadarStateParcel.aidl` is a forward declaration and the constants are not
  in them. Licence text is `LICENSES/Apache-2.0.txt`. Everything implementing
  them stays GPL-3.0-or-later, and Apache-2.0 combines into a GPL-3.0 whole,
  so the app's own licence is untouched. Do NOT normalise those headers, and
  keep those files free of any reference to the app behind them, or the
  permission means nothing. `scripts/check-licence-headers.py` pins each
  file's header, `InterfaceIsPermissiveImplementationIsNotTest` the set of
  `.aidl` and what the README and the grant name, and
  `ContractIsSelfContainedTest` the self-containment.
  A new `.aidl` fails until someone puts it on a side; a new `.kt` lands in
  the copyleft bucket and passes quietly, so decide deliberately.
  **The list exists in four places that must move together**:
  `PERMISSIVE_FILES` in that script, the README section it checks,
  `additional-permission.txt` and
  `InterfaceIsPermissiveImplementationIsNotTest`. A `.kt` missing from the
  test's list fails nothing, and then nothing checks that the grant names it.
- **`additional-permission.txt` covers writing a consumer** rather than
  copying our files: a section 7 grant that an app communicating solely
  through the interface is not, by virtue of that communication, a work based
  on this one. That qualifier is load-bearing and must survive any rewrite;
  without it the grant reaches an app that also embeds our GPL code. Do not
  argue in public docs that two apps over Binder are separate programs. The
  grant settles the question rather than taking a position on it.
- **`additional-terms.txt` holds the section 7(c) and 7(d) terms on the
  holder's GPL code**: whoever publishes a modified build gives it another
  name and an application id outside `es.jjrh.`, and does not present it as
  the original. A fork made only to send changes back is exempt, so the
  fork-and-PR route in `CONTRIBUTING.md` stays open. Whoever publishes any
  build, modified or not, does not present it as released by the original
  author, unless it is an unchanged copy of one that author released. GPLv3
  s.7 wants the notice in the source files, so every GPL file the
  licence-header check covers points at it, and
  `scripts/check-licence-headers.py` (`--fix` inserts the line) requires that.
  The six Apache-2.0 files carry no pointer, because the terms do not cover
  them, and the same check fails one that does.
- **A permissive file's imports stay platform-only** (`android.`, `java.`,
  `kotlin.`). Nothing enforces that, deliberately: every other check on this
  surface exists because its failure is SILENT, and this one's is not. A
  third-party import fails at build time on the copier's side, naming what
  they lack; an `androidx` one usually just resolves, because virtually every
  Android project already carries androidx. Neither is a licence problem
  while every artifact on the release runtime classpath is Apache-2.0, which
  `scripts/check-transitive-licences.py` reports on rather than gates. An
  import here necessarily lands on that classpath. Do not read the absence of
  a test as the absence of the rule.
- **A NEW FIELD ON `RadarStateParcel` IS A DISCLOSURE CHANGE.** Whatever
  crosses that wire reaches any app the rider has granted, and
  `settings_privacy_to_apps_body` is where they read what that is, in EVERY
  locale. On the MQTT side `HaClientDataDisclosureTest` forces it for a new
  topic family, for a new field in the shared discovery device block
  (`theDeviceBlockCarriesOnlyTheFieldsItDiscloses`), for a new key in the
  close-pass event (`theClosePassEventCarriesOnlyTheFieldsItDiscloses`) and
  for a new key in the `ride_final` event
  (`eachLocalesFinishedRideBulletNamesEveryKeyOfTheEvent`); a new key inside
  any other payload is not caught there and is disclosed by hand.
  There is no check at all for the cross-app side, so a field added here
  ships undisclosed with every gate green. Update the disclosure in the same
  commit.
