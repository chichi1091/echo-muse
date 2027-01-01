#!/bin/bash
# macOS: register the Google Calendar secret iCal URLs on the clipboard (one per line, up to 5) with the device.
# Each run replaces all registered URLs. "--clear" removes them.
# The URLs are never printed, passed as a process argument, or put in a broadcast (dumpsys keeps extras):
# they go over stdin into the app's private storage with run-as, then a plain broadcast tells the app to read them.
# Requires a debug build of Echo Muse (run-as does not work with release builds).
set -u
PKG=jp.nuits.echomuse
RECEIVER="am broadcast --include-stopped-packages -n jp.nuits.echomuse/.service.AdminCommandReceiver -a jp.nuits.echomuse"
MAX_URLS=5
# Keep in sync with CalendarFeed.isValidUrl.
URL_RE='^https://calendar\.google\.com/calendar/ical/[A-Za-z0-9._%+-]{1,200}/(private-[0-9a-f]{20,64}|public)/basic\.ics$'

fail() { echo "$1" >&2; exit 1; }

ADB=$(command -v adb || true)
[[ -n $ADB ]] || for candidate in "${ANDROID_HOME:-}/platform-tools/adb" "$HOME/Library/Android/sdk/platform-tools/adb"; do
    [[ -x $candidate ]] && { ADB=$candidate; break; }
done
[[ -n $ADB ]] || fail "adb not found. Add Android platform-tools to PATH or set ANDROID_HOME."

clear=0
case $# in
    0) ;;
    1) [[ $1 == --clear ]] && clear=1 || fail "Usage: $0 [--clear]   (URLs are read from the clipboard, not from arguments)" ;;
    *) fail "Usage: $0 [--clear]   (URLs are read from the clipboard, not from arguments)" ;;
esac

[[ $("$ADB" get-state 2>/dev/null) == device ]] ||
    fail "No device found over adb. Connect exactly one device with USB debugging enabled."

if ((clear)); then
    urls=""
else
    clip=$(pbpaste | head -c 4096 | tr -d '\r')
    urls=""
    count=0
    while IFS= read -r line || [[ -n $line ]]; do
        line=${line#"${line%%[![:space:]]*}"}
        line=${line%"${line##*[![:space:]]}"}
        [[ -z $line ]] && continue
        [[ $line =~ $URL_RE ]] ||
            fail "Line $((count + 1)) of the clipboard is not a Google Calendar secret iCal URL (https://calendar.google.com/calendar/ical/.../basic.ics). Nothing was sent."
        count=$((count + 1))
        ((count <= MAX_URLS)) || fail "More than $MAX_URLS URLs on the clipboard. Nothing was sent."
        urls+="${urls:+$'\n'}$line"
    done <<<"$clip"
    unset clip line
    ((count > 0)) || fail "The clipboard has no URL. Copy the \"Secret address in iCal format\" from Google Calendar settings, or use --clear."
fi

drop_incoming() { "$ADB" shell "run-as $PKG rm -f files/calendar/incoming.txt" </dev/null >/dev/null 2>&1; }

printf '%s' "$urls" | "$ADB" shell "run-as $PKG sh -c 'umask 077; mkdir -p files/calendar && cat > files/calendar/incoming.txt'" >/dev/null 2>&1
write_status=$?
unset urls
if ((write_status != 0)); then
    drop_incoming
    fail "Could not write to the app's private storage with run-as. Echo Muse must be installed as a debug build (run-as does not work with release builds)."
fi

out=$("$ADB" shell "$RECEIVER.ACTION_SET_CALENDAR" </dev/null 2>&1)
if ! [[ $out == *"result=0"* && $out == *'data="OK:'* ]]; then
    drop_incoming
    # Show only the app's fixed error text, never the raw device output.
    [[ $out =~ data=\"(ERROR:\ [^\"]*)\" ]] &&
        fail "Failed to set the calendar URLs: ${BASH_REMATCH[1]}"
    fail "Failed to set the calendar URLs. Make sure Echo Muse is installed."
fi
if ((clear)); then echo "Calendar URLs removed."; else echo "Calendar URLs registered: $count."; fi
