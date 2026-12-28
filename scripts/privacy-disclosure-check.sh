#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 JJ del Rio
# Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
# Privacy-disclosure freshness gate.
#
# Asserts the user-facing privacy copy stays consistent with the code:
#   0. every Privacy paragraph, and the "not affiliated" title, has Spanish
#      and Polish copy;
#   1. every outbound MQTT flow registered in the DataDisclosure anchor
#      (HaClient.kt) is disclosed in the Privacy screen's Home Assistant
#      paragraph;
#  1b. in every locale, that paragraph's close-pass bullet names the setting
#      that turns it on, in that locale's quotes, and each field the event
#      carries;
#   2. every user-facing manifest permission is named in that copy;
#   3. the core posture claims (backup transfer, HTTPS, "Not affiliated")
#      still appear in the user-facing copy and match the manifest's
#      backup configuration;
#   4. the saved approximate area's paragraph says it is not backed up, paired
#      with LocationCache storing it under noBackupFilesDir, the location
#      permission bullet keeps "never leaves the phone", and no English or
#      Spanish Privacy paragraph says location is read once per ride; likewise
#      the settings paragraph names two things the learned file holds (the
#      walk-away alarm's count and the last eBike lock state) as not backed up,
#      paired with the rules excluding it. The file also keeps which rides Home
#      Assistant got, named in the ride-history paragraph, which
#      HaClientDataDisclosureTest checks in every locale;
#   5. in every locale, the problem-report paragraph names each thing the
#      report holds, that it goes public, that times let a reader tell roughly
#      when the rider rode, and that the app sends nothing, paired with the
#      line count and the device roles in the code.
#
# The disclosure copy is externalised for i18n, so the search reads the
# `settings_privacy_*` strings of the English, Spanish and Polish strings*.xml
# files, not the Composable source and not every string: a keyword in a toast or
# an onboarding line says nothing about what the Privacy screen discloses. The
# Spanish and Polish copy are checked for every paragraph, the literal tokens
# (permission names, HTTPS) and the backup statements; the MQTT keywords are
# English words, so they are checked in English only, and the Home Assistant
# paragraph's close-pass bullet is checked field by field in all three. The
# DataDisclosure anchor itself stays in HaClient.kt (it is code, not copy).
#
# The companion unit test (HaClientDataDisclosureTest) proves the inverse for
# (1): that HaClient does not publish a topic family missing from the anchor.
# Together they force a new outbound flow to update both the anchor and the
# disclosure. Exits non-zero on any BLOCKER.
set -uo pipefail

cd "$(dirname "$0")/.." || exit 2

HACLIENT="app/src/main/java/es/jjrh/bikeradar/HaClient.kt"
STRINGS="app/src/main/res/values"
STRINGS_ES="app/src/main/res/values-es"
STRINGS_PL="app/src/main/res/values-pl"
MANIFEST="app/src/main/AndroidManifest.xml"
RULES="app/src/main/res/xml/data_extraction_rules.xml"

# Install-time / capability permissions that carry no data and need no
# user-facing disclosure. Everything else must be named in the Privacy copy.
PERMISSION_ALLOWLIST="INTERNET RECEIVE_BOOT_COMPLETED VIBRATE \
FOREGROUND_SERVICE_CONNECTED_DEVICE FOREGROUND_SERVICE_SHORT_SERVICE \
FOREGROUND_SERVICE_MEDIA_PROJECTION"

fail=0
blocker() { echo "BLOCKER: $*"; fail=1; }

for f in "$HACLIENT" "$MANIFEST" "$RULES"; do
    [ -f "$f" ] || { echo "BLOCKER: missing file $f"; exit 2; }
done
# An unmatched glob stays as written, so it fails the -f test too.
for d in "$STRINGS" "$STRINGS_ES" "$STRINGS_PL"; do
    for f in "$d"/strings*.xml; do
        [ -f "$f" ] || { echo "BLOCKER: missing file $f"; exit 2; }
    done
done

# Every line of a locale's strings*.xml files. awk ends each file's last line.
all_strings() { awk 1 "$1"/strings*.xml; }
privacy_copy() { all_strings "$1" | sed -n 's/.*<string name="settings_privacy_[^"]*">\(.*\)<\/string>.*/\1/p'; }
string_named() { all_strings "$1" | sed -n "s/.*<string name=\"$2\">\(.*\)<\/string>.*/\1/p"; }
has() { printf '%s' "$1" | grep -qF -- "$2"; }
# A string with its entities and backslash escapes dropped.
plain() {
    printf '%s' "$1" | sed -E 's/&#[0-9]+;|&#[xX][0-9a-fA-F]+;|&[a-zA-Z]+;//g; s/\\[uU][0-9a-fA-F]{4}//g; s/\\.//g'
}
# True when a string would show the rider at least one letter. Entities and
# backslash escapes are dropped first, since every invisible form (spaces,
# no-break and zero-width spaces, quotes, newlines) is one of those or is not
# a letter.
has_text() { plain "$1" | grep -q '[A-Za-z]'; }
PRIVACY_EN="$(privacy_copy "$STRINGS")"
PRIVACY_ES="$(privacy_copy "$STRINGS_ES")"
PRIVACY_PL="$(privacy_copy "$STRINGS_PL")"
[ -n "$PRIVACY_EN" ] || { echo "BLOCKER: no settings_privacy_* strings parsed from $STRINGS"; exit 2; }
[ -n "$PRIVACY_ES" ] || { echo "BLOCKER: no settings_privacy_* strings parsed from $STRINGS_ES"; exit 2; }
[ -n "$PRIVACY_PL" ] || { echo "BLOCKER: no settings_privacy_* strings parsed from $STRINGS_PL"; exit 2; }

# 0. Every Privacy paragraph shows some text in Spanish and Polish. Lint
#    catches a missing translation; an empty one, or one Android renders as
#    nothing, passes lint and shows the rider nothing (see has_text).
mapfile -t privacy_keys < <(all_strings "$STRINGS" | grep -oE '<string name="settings_privacy_[^"]+"' | sed 's/.*name="//; s/"$//')
for k in "${privacy_keys[@]}"; do
    has_text "$(string_named "$STRINGS_ES" "$k")" \
        || blocker "Privacy paragraph '$k' is missing or empty in the Spanish copy ($STRINGS_ES)"
    has_text "$(string_named "$STRINGS_PL" "$k")" \
        || blocker "Privacy paragraph '$k' is missing or empty in the Polish copy ($STRINGS_PL)"
done
has_text "$(string_named "$STRINGS_ES" settings_about_unaffiliated_title)" \
    || blocker "the 'not affiliated' title is missing or empty in the Spanish copy ($STRINGS_ES)"
has_text "$(string_named "$STRINGS_PL" settings_about_unaffiliated_title)" \
    || blocker "the 'not affiliated' title is missing or empty in the Polish copy ($STRINGS_PL)"

# 1. Anchor disclosure keywords must appear in the Home Assistant paragraph,
#    the one the anchor names. Several also appear in other paragraphs
#    ("battery", "close-pass", "summary"), which would otherwise stand in for it.
#    Pull the outbound listOf(...) block, take its quoted strings in order, and
#    keep every 3rd one - the disclosureKeyword of each
#    Flow(topicFamily, category, disclosureKeyword).
HA_PARA="$(string_named "$STRINGS" settings_privacy_to_ha_publish)"
[ -n "$HA_PARA" ] || blocker "settings_privacy_to_ha_publish missing from $STRINGS"
keywords="$(
    awk '/val outbound/{f=1} f{print} f && /^    \)/{exit}' "$HACLIENT" \
        | grep -oE '"[^"]*"' \
        | sed 's/^"//; s/"$//' \
        | awk 'NR % 3 == 0'
)"
if [ -z "$keywords" ]; then
    blocker "could not parse DataDisclosure.outbound keywords from $HACLIENT"
else
    mapfile -t kw_arr <<<"$keywords"
    for kw in "${kw_arr[@]}"; do
        [ -z "$kw" ] && continue
        has "$HA_PARA" "$kw" \
            || blocker "outbound flow '$kw' (DataDisclosure) is not disclosed in the Home Assistant paragraph (settings_privacy_to_ha_publish)"
    done
fi

# 1b. Each close-pass event field rides a topic the anchor already registers,
#     so check 1 cannot see one go undisclosed. In every locale the bullet
#     names the setting that turns it on, read from that locale's
#     settings_radar_close_pass_title so a renamed setting fails here, and each
#     field the event carries (HaClientDataDisclosureTest pins that field
#     list). The setting is matched whole, inside the locale's quotes, on the
#     raw strings, so a title that is only part of the bullet's text does not
#     pass. Scoped to the bullet, from its opening phrase to the next line
#     break or the end: the ride-summary bullet shares several of these words.
#     The locale is passed as its values directory.
close_pass_bullet() { # paragraph, the phrase that opens the bullet
    local p="$1" lead="$2" rest
    rest="${p#*"$lead"}"
    [ "$rest" = "$p" ] && return 1
    printf '%s' "${rest%%\\n*}"
}
check_close_pass() { # locale, values directory, the phrase that opens the bullet, opening quote, closing quote, tokens...
    local label="$1" dir="$2" lead="$3" open="$4" close="$5" bullet setting kw
    shift 5
    if ! bullet="$(close_pass_bullet "$(string_named "$dir" settings_privacy_to_ha_publish)" "$lead")"; then
        blocker "the $label Home Assistant paragraph has no bullet starting '$lead'"
        return
    fi
    setting="$(string_named "$dir" settings_radar_close_pass_title)"
    if ! plain "$setting" | grep -q '[[:alpha:]]'; then
        blocker "the $label setting title (settings_radar_close_pass_title) is missing or has no letter, so the close-pass bullet cannot be checked against it"
    else
        has "$bullet" "$open$setting$close" \
            || blocker "the $label close-pass bullet (settings_privacy_to_ha_publish) does not name the setting '$setting' in its quotes"
    fi
    for kw in "$@"; do
        has "$bullet" "$kw" || blocker "the $label close-pass bullet (settings_privacy_to_ha_publish) lost '$kw'"
    done
}
check_close_pass English "$STRINGS" "close-pass log" '\"' '\"' \
    "the time" "your speed" "size" "side" "clearance" "distance behind" \
    "closing speed" "threshold" "very close" "grazing"
check_close_pass Spanish "$STRINGS_ES" "registro de adelantamientos ajustados" '«' '»' \
    "la hora" "tu velocidad" "tamaño del vehículo" "el lado" \
    "distancia lateral" "distancia por detrás" "velocidad de aproximación" "umbral" "muy ajustado" "casi un roce"
check_close_pass Polish "$STRINGS_PL" "dziennik bliskich wyprzedzeń" '„' '”' \
    "czas" "Twoja prędkość" "wielkość pojazdu" "strona" "odstęp" \
    "odległość z tyłu" "prędkość zbliżania" "próg" "bardzo blisko" "o włos"

# 2. Every user-facing manifest permission must be named in the Privacy copy.
perms="$(grep -oE 'android\.permission\.[A-Z_]+' "$MANIFEST" \
    | sed 's/android\.permission\.//' | sort -u)"
if [ -z "$perms" ]; then
    # Without this the loop below runs once with an empty pattern, and
    # `grep -qF ""` matches every line, so every permission check passes.
    blocker "could not parse any permission from $MANIFEST"
fi
mapfile -t perm_arr <<<"$perms"
for p in "${perm_arr[@]}"; do
    case " $PERMISSION_ALLOWLIST " in
        *" $p "*) continue ;;
    esac
    has "$PRIVACY_EN" "$p" \
        || blocker "manifest permission '$p' is not named in the Privacy copy (settings_privacy_*)"
    has "$PRIVACY_ES" "$p" \
        || blocker "manifest permission '$p' is not named in the Spanish Privacy copy"
    has "$PRIVACY_PL" "$p" \
        || blocker "manifest permission '$p' is not named in the Polish Privacy copy"
done

# 2b. Permissions this app DECLARES, not only ones it uses. A custom permission
#     is how another app is let at the radar, and it is not in the
#     android.permission namespace, so check 2 above cannot see it at all.
#     Inert until one is declared, which is the point: it fires on the commit
#     that adds one.
# `<uses-permission` does not contain the substring `<permission`, so no guard
# against it is needed and one keyed on trailing whitespace missed the wrapped
# multi-line form the manifest actually uses.
declared="$(awk '/<permission/,/\/>/' "$MANIFEST" \
    | grep -oE 'android:name="[^"]+"' | sed 's/android:name="//; s/"//')"
if [ -n "$declared" ]; then
    mapfile -t decl_arr <<<"$declared"
    for d in "${decl_arr[@]}"; do
        [ -z "$d" ] && continue
        # By name, so adding a second permission cannot ride in on the first
        # one's disclosure.
        has "$PRIVACY_EN" "$d" \
            || blocker "this app declares '$d', which lets another app in, and the Privacy copy never names it"
        has "$PRIVACY_ES" "$d" \
            || blocker "this app declares '$d', which lets another app in, and the Spanish Privacy copy never names it"
        has "$PRIVACY_PL" "$d" \
            || blocker "this app declares '$d', which lets another app in, and the Polish Privacy copy never names it"
    done
fi

# 2c. A cross-app data path is a second outbound channel. The anchor in
#     HaClient models MQTT only, so nothing above can see this one.
#
#     Scoped to the paragraph, not the file: two other paragraphs already
#     contain "never leaves the phone", so a file-wide grep matched one of
#     those and passed with this section deleted.
if [ -f "app/src/main/java/es/jjrh/bikeradar/access/RadarAccess.kt" ]; then
    apps_para=$(string_named "$STRINGS" settings_privacy_to_apps_body)
    if [ -z "$apps_para" ]; then
        blocker "the radar can be shared with other apps but the Privacy copy has no sharing paragraph"
    else
        for kw in "not over the network" "up to that app" "Apps allowed to use your radar" "say yes"; do
            printf '%s' "$apps_para" | grep -qF "$kw" \
                || blocker "the sharing paragraph is missing '$kw'"
        done
    fi
fi

# 3. Posture claims must still appear in the user-facing copy, and the
#    backup claim must match the manifest: credentials-in-backup is a
#    deliberate, disclosed posture (settings + HA creds transfer to a new
#    phone), so the copy and allowBackup must flip together, never alone.
has "$PRIVACY_EN" "backup" || blocker "backup-transfer disclosure missing from the Privacy copy (settings_privacy_*)"
has "$PRIVACY_ES" "copia de seguridad" || blocker "backup-transfer disclosure missing from the Spanish Privacy copy"
has "$PRIVACY_PL" "kopii zapasowej" || blocker "backup-transfer disclosure missing from the Polish Privacy copy"
if has "$PRIVACY_EN" "backup" && ! grep -qF 'android:allowBackup="true"' "$MANIFEST"; then
    blocker "Privacy copy discloses backup transfer but the manifest disables backup"
fi
if grep -qF 'android:allowBackup="true"' "$MANIFEST" && ! grep -qF 'android:dataExtractionRules=' "$MANIFEST"; then
    blocker "allowBackup is on without dataExtractionRules - backup scope must be explicit"
fi
# The "stays on your phone" claims for ride history / capture logs / crash
# reports / link journal / screenshots depend on the external-storage excludes
# (Auto Backup includes getExternalFilesDir() by DEFAULT), and the "encrypted
# with your screen lock" claim depends on refusing un-encryptable cloud backups.
# Per section, since the rules exclude other files too.
# The whole element, on the section joined to one line with comments dropped,
# so an include or a commented-out exclude does not pass.
for section in cloud-backup device-transfer; do
    awk "/<$section/,/<\/$section>/" "$RULES" | tr '\n' ' ' | sed -E 's/<!--([^-]|-[^-])*-->//g' \
        | grep -qE '<exclude[[:space:]]+domain="external"[[:space:]]+path="\."' \
        || blocker "external storage must be excluded from BOTH cloud backup and device transfer (data_extraction_rules.xml): not from $section"
done
grep -qF 'disableIfNoEncryptionCapabilities="true"' "$RULES" \
    || blocker "cloud backup must refuse devices without a lock-screen secret (the screen-lock encryption claim depends on it)"
# Anything stored in SharedPreferences rides the backup, so a paragraph about
# one of those values may not claim it stays on the device. This exists because
# the manual-coordinate paragraph said "on this phone only ... never sent
# anywhere" while every check above passed: they prove the backup posture is
# DISCLOSED SOMEWHERE, not that a specific paragraph agrees with it. Each
# paragraph about a SharedPreferences value must name the backup and must not
# use a stays-on-the-device phrase. The phrase lists catch the English and
# Spanish wordings seen so far and likely Polish ones, not every one: a
# paragraph that says it in other words passes, so read every locale side by
# side when one of these changes.
backup_paragraph() { # key, what it holds
    local en es pl
    en="$(string_named "$STRINGS" "$1")"
    es="$(string_named "$STRINGS_ES" "$1")"
    pl="$(string_named "$STRINGS_PL" "$1")"
    [ -n "$en" ] || { blocker "$1 missing from the Privacy copy ($STRINGS)"; return; }
    # Lower-cased so a phrase that opens a sentence still matches.
    case "${en,,}" in
        *"this phone only"*|*"never sent anywhere"*|*"never leaves"*|*"stay on your phone"*|*"stays on your phone"*|*"stay on this phone"*)
            blocker "the paragraph on $2 ($1) claims it stays on the device, but it is SharedPreferences and travels in the Android backup" ;;
    esac
    has "$en" "backup" \
        || blocker "the paragraph on $2 ($1) must say it is included in the Android backup"
    case "${es,,}" in
        *"solo en este"*|*"solo en tu"*|*"nunca se envía"*|*"nunca sale"*|*"se queda en tu"*|*"se quedan en tu"*)
            blocker "the Spanish paragraph on $2 ($1) claims it stays on the device" ;;
    esac
    has "$es" "copia de seguridad" \
        || blocker "the Spanish paragraph on $2 ($1) must say it is included in the Android backup"
    case "${pl,,}" in
        *"tylko w tym telefonie"*|*"tylko na tym telefonie"*|*"opuszcza telefon"*|*"pozostaje w telefonie"*|*"pozostają w telefonie"*|*"pozostaje na telefonie"*|*"pozostają na telefonie"*)
            blocker "the Polish paragraph on $2 ($1) claims it stays on the device" ;;
    esac
    has "$pl" "kopii zapasowej" \
        || blocker "the Polish paragraph on $2 ($1) must say it is included in the Android backup"
}
backup_paragraph settings_privacy_on_phone_settings "your settings"
backup_paragraph settings_privacy_on_phone_creds "the Home Assistant URL and token"
# A rider's home coordinates are the worst value to be wrong about.
backup_paragraph settings_privacy_on_phone_location "the manual coordinates"
# The granted-app list, whenever the copy has a sharing paragraph (2c above
# requires one while the radar can be shared).
if [ -n "$(string_named "$STRINGS" settings_privacy_to_apps_body)" ]; then
    backup_paragraph settings_privacy_to_apps_body "the granted-app list"
fi

# The saved approximate area is left out of the backup, which is what keeps
# "never leaves the phone" true for location (the learned file checked below is
# left out too). Its paragraph must say so, paired with the code that makes it
# so. Checked on that key alone: "left out of your Android backup" already
# appears in another paragraph, and backup_paragraph() would pass on "not in
# your Android backup".
LOCATION_CACHE="app/src/main/java/es/jjrh/bikeradar/LocationCache.kt"
area_en="$(string_named "$STRINGS" settings_privacy_on_phone_approx_location)"
area_es="$(string_named "$STRINGS_ES" settings_privacy_on_phone_approx_location)"
area_pl="$(string_named "$STRINGS_PL" settings_privacy_on_phone_approx_location)"
has "$area_en" "not in your Android backup" \
    || blocker "the saved-area paragraph (settings_privacy_on_phone_approx_location) must say it is not in your Android backup"
has "$area_es" "no está en tu copia de seguridad de Android" \
    || blocker "the Spanish saved-area paragraph must say it is not in the Android backup"
has "$area_pl" "bez przenoszenia w kopii zapasowej Androida" \
    || blocker "the Polish saved-area paragraph must say it is not in the Android backup"
grep -qF 'noBackupFilesDir' "$LOCATION_CACHE" \
    || blocker "the Privacy copy says the saved area is not backed up, but $LOCATION_CACHE no longer stores it under noBackupFilesDir"
# The learned file is what the settings store's neighbourhood leaves out of
# the backup. The settings paragraph, which otherwise says everything there
# travels, must name two things it keeps, the walk-away alarm's switch-offs and
# the last eBike lock state heard, paired with the rules that make it true. The
# file also keeps which rides Home Assistant got, named in the ride-history
# paragraph, which HaClientDataDisclosureTest checks in every locale.
settings_en="$(string_named "$STRINGS" settings_privacy_on_phone_settings)"
settings_es="$(string_named "$STRINGS_ES" settings_privacy_on_phone_settings)"
settings_pl="$(string_named "$STRINGS_PL" settings_privacy_on_phone_settings)"
case "${settings_en,,}" in *"walk-away alarm learns"*"not in your android backup"*) ;; *)
    blocker "the settings paragraph (settings_privacy_on_phone_settings) must say what the walk-away alarm learns is not in your Android backup" ;;
esac
case "${settings_es,,}" in *"alarma al alejarte aprende"*"no está en tu copia de seguridad de android"*) ;; *)
    blocker "the Spanish settings paragraph must say what the walk-away alarm learns is not in the Android backup" ;;
esac
case "${settings_pl,,}" in *"uczy się alarm oddalenia się"*"nie jest przenoszony w kopii zapasowej"*) ;; *)
    blocker "the Polish settings paragraph must say what the walk-away alarm learns is not in the Android backup" ;;
esac
case "${settings_en,,}" in *"last ebike lock state the phone heard"*"not in your backup"*) ;; *)
    blocker "the settings paragraph (settings_privacy_on_phone_settings) must say the last eBike lock state heard is not in your backup" ;;
esac
case "${settings_es,,}" in *"último estado de bloqueo de la ebike"*"no viaja en tu copia de seguridad"*) ;; *)
    blocker "the Spanish settings paragraph must say the last eBike lock state heard is not in the backup" ;;
esac
case "${settings_pl,,}" in *"ostatni stan blokady roweru"*"nie trafia do kopii zapasowej"*) ;; *)
    blocker "the Polish settings paragraph must say the last eBike lock state heard is not in the backup" ;;
esac
# The exception's "not in your backup" also satisfies backup_paragraph() above,
# so the sentence saying the settings themselves travel is checked by name.
case "${settings_en,,}" in *"travel in your android backup"*) ;; *)
    blocker "the settings paragraph (settings_privacy_on_phone_settings) must still say your settings travel in your Android backup" ;;
esac
case "${settings_es,,}" in *"viajan en tu copia de seguridad de android"*) ;; *)
    blocker "the Spanish settings paragraph must still say your settings travel in the Android backup" ;;
esac
case "${settings_pl,,}" in *"są przenoszone w kopii zapasowej androida"*) ;; *)
    blocker "the Polish settings paragraph must still say your settings travel in the Android backup" ;;
esac
# The whole element, on the section joined to one line with comments dropped:
# a path alone would also match an include, another domain or a commented-out
# exclude.
for section in cloud-backup device-transfer; do
    awk "/<$section/,/<\/$section>/" "$RULES" | tr '\n' ' ' | sed -E 's/<!--([^-]|-[^-])*-->//g' \
        | grep -qE '<exclude[[:space:]]+domain="sharedpref"[[:space:]]+path="bike_radar_learned\.xml"' \
        || blocker "the Privacy copy says what the learned file keeps, such as the walk-away alarm's switch-offs, the last eBike lock state heard and which rides Home Assistant got, is not backed up, but $section does not exclude bike_radar_learned.xml"
done
perms_en="$(string_named "$STRINGS" settings_privacy_permissions_body)"
perms_es="$(string_named "$STRINGS_ES" settings_privacy_permissions_body)"
perms_pl="$(string_named "$STRINGS_PL" settings_privacy_permissions_body)"
has "$perms_en" "never tracks you, never leaves the phone" \
    || blocker "the location permission bullet lost 'never tracks you, never leaves the phone'"
has "$perms_es" "nunca te rastrea ni sale del teléfono" \
    || blocker "the Spanish location permission bullet lost 'nunca te rastrea ni sale del teléfono'"
has "$perms_pl" "bez śledzenia i wysyłania poza telefon" \
    || blocker "the Polish location permission bullet lost 'bez śledzenia i wysyłania poza telefon'"
has "$perms_en" "save your ride each time the radar goes off" \
    || blocker "the wakelock bullet lost 'save your ride each time the radar goes off'"
has "$perms_es" "guardar la ruta cada vez que el radar se apaga" \
    || blocker "the Spanish wakelock bullet lost 'guardar la ruta cada vez que el radar se apaga'"
has "$perms_pl" "zapisanie przejazdu przy każdym wyłączeniu radaru" \
    || blocker "the Polish wakelock bullet lost 'zapisanie przejazdu przy każdym wyłączeniu radaru'"
has "$perms_en" "save it again and show its summary once the ride ends" \
    || blocker "the wakelock bullet lost 'save it again and show its summary once the ride ends'"
has "$perms_es" "volver a guardarla y mostrar su resumen cuando la ruta termina" \
    || blocker "the Spanish wakelock bullet lost 'volver a guardarla y mostrar su resumen cuando la ruta termina'"
has "$perms_pl" "ponowne zapisanie go i pokazanie podsumowania" \
    || blocker "the Polish wakelock bullet lost 'ponowne zapisanie go i pokazanie podsumowania'"
# The ride-history paragraph is a closed list, so the ride under way, one that
# waits because the history cannot take it, the count of urgent warnings, each
# thing kept of one (the repeat count, the stopped flag and the call flag
# included), and the radar's disconnects with the longest, are named in every
# locale. Polish is checked for presence too; read the three side by side when
# it changes.
rides_en="$(string_named "$STRINGS" settings_privacy_on_phone_rides)"
rides_es="$(string_named "$STRINGS_ES" settings_privacy_on_phone_rides)"
rides_pl="$(string_named "$STRINGS_PL" settings_privacy_on_phone_rides)"
for kw in "The ride under way is saved there too" "waits there until it can" "how many urgent warnings there were" "each urgent warning" "with their count" "whether you were stopped" "distance behind" "closing speed the radar reported" "your speed then" "whether a call" "the radar disconnected" "how long the longest lasted"; do
    has "$rides_en" "$kw" || blocker "the ride-history paragraph (settings_privacy_on_phone_rides) lost '$kw'"
done
for kw in "se guarda también la ruta en curso" "espera ahí hasta que se pueda" "cuántos avisos urgentes hubo" "cada aviso urgente" "cuántas veces se repitieron" "si la bici estaba parada" "distancia por detrás" "velocidad de aproximación que indicó el radar" "tu velocidad en ese momento" "si una llamada" "se desconectó el radar" "cuánto duró la desconexión más larga"; do
    has "$rides_es" "$kw" || blocker "the Spanish ride-history paragraph lost '$kw'"
done
for kw in "zapisywany jest też trwający przejazd" "czeka tam, aż będzie to możliwe" "liczba pilnych ostrzeżeń" "każdego pilnego ostrzeżenia" "z liczbą powtórzeń" "czy rower stał" "odległością z tyłu" "prędkością zbliżania podanymi przez radar" "Twoją prędkością" "czy trwała rozmowa" "rozłączeń radaru" "czas najdłuższego z nich"; do
    has "$rides_pl" "$kw" || blocker "the Polish ride-history paragraph lost '$kw'"
done

# 5. The problem report is posted in public, so its paragraph is a closed list
#    like the ride history's, and the line count and the role names it quotes
#    are read from the code that sets them.
report_en="$(string_named "$STRINGS" settings_privacy_on_phone_report)"
report_es="$(string_named "$STRINGS_ES" settings_privacy_on_phone_report)"
report_pl="$(string_named "$STRINGS_PL" settings_privacy_on_phone_report)"
for kw in "post on GitHub, where issues are public" "shows you all of it first" "app version" "make, model and Android version" "firmware version" "setup is finished" "alerts are on or paused" "alert volume and distance" "before a ride ends" "Experimental features" "which permissions are granted" "Home Assistant publish worked, and if not, why" "reports distance only" "how far the eBike data has got" "which Bluetooth services the radar and dashcam offered" "where their last connections stopped" "could read its own files" "dated in whole days" "a count of the readings" "capture logs and crash reports" "restarted unexpectedly" "newest 30 lines of the connection log" "newest crash" "errors linked to it" "[radar], [camera] or [device]" "roughly when you rode" "The app sends nothing" "whether you chose a radar and set up a dashcam, eBike data and Home Assistant" "how many reported a vehicle" "last outcome was first seen" "newest crash\\'s type" "whether the walk-away alarm\\'s notification is turned off" "whether the dashcam light\\'s auto-switch is on" "whether the dashcam is paired"; do
    has "$report_en" "$kw" || blocker "the problem-report paragraph (settings_privacy_on_phone_report) lost '$kw'"
done
for kw in "publiques en GitHub, donde todo es público" "te lo muestra entero" "versión de la app" "la marca, el modelo y la versión de Android" "versión del firmware" "terminaste la configuración" "activadas o en pausa" "volumen y distancia de alerta" "tiempo debe llevar apagado el radar para que termine la ruta" "Experimental" "qué permisos has concedido" "publicación en Home Assistant y, si no, por qué" "solo mide la distancia" "datos de la eBike (por ejemplo" "qué servicios Bluetooth ofrecieron el radar y la cámara delantera" "dónde se detuvieron sus últimas conexiones" "pudo leer sus propios archivos" "en días enteros" "cuántas lecturas" "registros de capturas e informes de fallos" "se reinició la app de forma inesperada" "30 líneas más recientes del registro de conexiones" "fallo más reciente" "errores vinculados a él" "[radar], [camera] o [device]" "aproximadamente cuándo montaste en bici" "La app no envía nada" "si elegiste un radar y si configuraste la cámara delantera, los datos de la eBike y Home Assistant" "cuántas eran de un vehículo" "se vio por primera vez el último resultado de cada conexión" "el tipo del fallo más reciente" "si la notificación de la alarma al alejarte está desactivada" "si el cambio automático de la luz de la cámara está activado" "si la cámara delantera está emparejada"; do
    has "$report_es" "$kw" || blocker "the Spanish problem-report paragraph lost '$kw'"
done
for kw in "na GitHubie, gdzie wszystko jest publiczne" "pokazuje go w całości" "wersję aplikacji" "markę, model i wersję Androida" "wersję oprogramowania radaru" "konfiguracja została zakończona" "włączone lub wstrzymane" "głośność i odległość ostrzegania" "od wyłączenia radaru kończy się przejazd" "funkcje eksperymentalne" "przyznane uprawnienia" "publikacji do Home Assistant, a w razie niepowodzenia także jego przyczynę" "podaje tylko odległość" "stan odbioru danych eBike" "usługi Bluetooth udostępnione przez radar i kamerę" "zatrzymały się ich ostatnie połączenia" "mogła odczytać swoje pliki" "w pełnych dniach" "liczbę odczytów" "dzienników przechwytywania i raportów awarii" "nieoczekiwanych restartów aplikacji" "30 najnowszych wpisów dziennika połączeń" "najnowszej awarii" "typy powiązanych z nią błędów" "[radar], [camera] lub [device]" "w przybliżeniu ustalić, kiedy" "Aplikacja niczego nie wysyła" "czy wybrano radar oraz czy skonfigurowano kamerę, dane eBike i Home Assistant" "wskazań pojazdów" "po raz pierwszy odnotowano ostatni wynik każdego połączenia" "typ najnowszej awarii" "czy powiadomienie o alarmie oddalenia się jest wyłączone" "czy włączono automatyczne przełączanie światła kamery" "czy kamera jest sparowana"; do
    has "$report_pl" "$kw" || blocker "the Polish problem-report paragraph lost '$kw'"
done
grep -qF 'const val MAX_JOURNAL_LINES = 30' app/src/main/java/es/jjrh/bikeradar/PublicReport.kt \
    || blocker "the problem-report paragraph says the newest 30 lines, but PublicReport.MAX_JOURNAL_LINES is no longer 30"
for role in '"[radar]"' '"[camera]"' '"[device]"'; do
    grep -qF "$role" app/src/main/java/es/jjrh/bikeradar/ReportJournal.kt \
        || blocker "the problem-report paragraph names the role $role, which ReportJournal no longer shows"
done

# Location is read while the app is open, not once per ride.
case "${PRIVACY_EN,,}" in *"once per ride"*) blocker "the Privacy copy says location is read once per ride" ;; esac
case "${PRIVACY_ES,,}" in *"una vez por ruta"*) blocker "the Spanish Privacy copy says location is read once per ride" ;; esac

has "$PRIVACY_EN" "HTTPS" || blocker "network claim 'HTTPS' missing from the Privacy copy (settings_privacy_*)"
has "$PRIVACY_ES" "HTTPS" || blocker "network claim 'HTTPS' missing from the Spanish Privacy copy"
has "$PRIVACY_PL" "HTTPS" || blocker "network claim 'HTTPS' missing from the Polish Privacy copy"
has "$(string_named "$STRINGS" settings_about_unaffiliated_title)" "Not affiliated" \
    || blocker "'Not affiliated' disclaimer missing from the About copy (settings_about_unaffiliated_title)"

if [ "$fail" -ne 0 ]; then
    echo "privacy-disclosure-check: FAIL"
    exit 1
fi
echo "privacy-disclosure-check: PASS"
