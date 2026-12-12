#!/bin/bash
# Makes BLEUnlock Companion the Device Owner WITHOUT signing out of any account.
#
# Android refuses to set a Device Owner while accounts exist. It checks accounts once at
# boot (and when accounts change), and only sees accounts whose provider app is enabled.
# So: switch off the apps that own the accounts, reboot, set the owner, switch them back on.
# Account data, 2FA apps and passkeys are untouched (disabling an app keeps its data).
#
# Needs: adb connected to the phone (USB or Wireless debugging), the companion installed,
# no other users or Private space on the phone.
# Usage: tools/set-device-owner.sh [-s <adb serial>]
#   Over Wireless debugging use the mDNS serial (adb-XXXX._adb-tls-connect._tcp from
#   `adb devices`): it reconnects by itself after the reboot. An IP:5555 connection does not.
set -euo pipefail

ADMIN=com.github.macsinspace.bleunlockcompanion/.AdminReceiver
ADB=(adb)
[ "${1:-}" = "-s" ] && ADB=(adb -s "$2")
sh() { "${ADB[@]}" shell "$@" | tr -d '\r'; }

wait_boot() {
    "${ADB[@]}" wait-for-device
    until [ "$(sh getprop sys.boot_completed 2>/dev/null)" = 1 ]; do sleep 2; done
    # Android computes its account check shortly after boot; until then it refuses.
    for _ in $(seq 1 40); do
        "${ADB[@]}" logcat -d 2>/dev/null | grep -q 'Finished calculating hasIncompatibleAccountsTask' && return
        sleep 3
    done
}

if sh dpm list-owners | grep -q "$ADMIN"; then echo "Already Device Owner."; exit 0; fi
sh pm path "${ADMIN%%/*}" >/dev/null || { echo "Install BLEUnlock Companion first."; exit 1; }

users=$(sh pm list users | grep -c 'UserInfo{' || true)
if [ "$users" -gt 1 ]; then
    echo "The phone has $users users (Private space counts). Remove the extra ones first:"
    sh pm list users | sed -E 's/UserInfo\{([0-9]+):([^:]*):.*/  user \1: \2/' | grep user
    exit 1
fi

# Account types present (names of accounts are never printed). Several apps can provide the
# same type (e.g. Microsoft Authenticator and Company Portal both provide work accounts);
# when one is switched off Android falls back to the next, so keep going until none is left.
types=$(sh dumpsys account | grep -oE 'Account \{name=[^}]*, type=[^}]+\}' | sed -E 's/.*type=([^}]+)\}/\1/' | sort -u)
pkgs=()

restore() {
    for p in ${pkgs[@]+"${pkgs[@]}"}; do sh pm enable "$p" >/dev/null 2>&1 && echo "  re-enabled $p"; done
}
trap restore EXIT

providers() { # "type package" for each of $types that still has a provider
    local dump; dump=$(sh dumpsys account)
    for t in $types; do
        grep -F "AuthenticatorDescription {type=$t}" <<<"$dump" | grep -oE 'ComponentInfo\{[^/]+' \
            | cut -d'{' -f2 | sed "s|^|$t |" || true
    done | sort -u
}

if [ -n "$types" ]; then
    # Every app that CAN provide each type in use, not just the active one (from the
    # companion's AccountTypesProvider). All of a type's providers go off together, so the
    # type has none left: Android then keeps those accounts. If only some went off, another
    # would take the type over and Android would delete its accounts.
    all=$(sh content query --uri content://com.github.macsinspace.bleunlockcompanion.accounttypes \
          | sed -nE 's/^Row: [0-9]+ type=(.*), package=(.*)$/\1 \2/p')
    [ -n "$all" ] || { echo "Update BLEUnlock Companion (0.6.3 or later) and run this again."; exit 1; }
    first=$(for t in $types; do awk -v t="$t" '$1 == t' <<<"$all"; done | sort -u)
    for t in $types; do
        grep -q "^$t " <<<"$first" || { echo "No provider found for account type $t; not continuing."; exit 1; }
    done
    echo "Accounts come from: $(cut -d' ' -f2 <<<"$first" | sort -u | tr '\n' ' ')"
    echo "Switching those apps off for one reboot (their data is kept)…"
    for p in $(cut -d' ' -f2 <<<"$first" | sort -u); do
        sh pm disable-user --user 0 "$p" >/dev/null && pkgs+=("$p")
    done
    # Android updates its provider list a few seconds later. Reboot only once no provider is
    # left, or the boot-time check still sees the accounts. If ANOTHER app takes over an
    # account type (Microsoft Authenticator and Company Portal both provide work accounts),
    # stop at once: Android deletes accounts whose type moves to a different app.
    for _ in $(seq 1 30); do
        now=$(providers)
        moved=$(comm -13 <(echo "$first") <(echo "$now") | grep . || true) # backstop
        if [ -n "$moved" ]; then
            echo "Stopped: another app also provides these accounts:"
            sed 's/^/  /' <<<"$moved"
            echo "Uninstall it (or sign out of that account type) and run this again."
            exit 1   # the trap switches everything back on
        fi
        [ -z "$now" ] && break
        sleep 1
    done
    [ -n "$(providers)" ] && { echo "Android still lists the account providers; try again."; exit 1; }
    echo "Rebooting the phone…"
    "${ADB[@]}" reboot
    sleep 5
    wait_boot
fi

echo "Setting Device Owner…"
out=$(sh dpm set-device-owner "$ADMIN" 2>&1 || true)
if grep -q '^Success' <<<"$out"; then
    echo "Done: BLEUnlock Companion is the Device Owner."
else
    echo "Failed:"; grep -vE '^\s+at ' <<<"$out" | head -3
    exit 1
fi
# trap re-enables the apps; accounts come back straight away.
