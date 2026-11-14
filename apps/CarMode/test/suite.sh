#!/bin/bash
# Car mode regression suite (step 14; from the TaskView lab suite, docs/car-mode-taskview.md
# 5.7). Needs SystemUI with CarMapService and the CarMode app on a connected userdebug
# device (adb root), with Jelly, Etar and Files (com.android.documentsui). Prints
# PASS/FAIL per scenario, exits non-zero on a failure. Leaves the car screen running.

c() { adb shell am broadcast -a org.isoline.carmode.CMD -p org.isoline.carmode --es cmd "$1" >/dev/null; }
clr() { adb logcat -c; adb logcat -b events -c; }
unl() { adb shell input keyevent WAKEUP; adb shell wm dismiss-keyguard; }
B='am broadcast -a org.isoline.carmode.CMD -p org.isoline.carmode --es cmd'
CAR=org.isoline.carmode/.CarHomeActivity
APPS='org.lineageos.jelly|org.lineageos.etar|com.android.documentsui'
L() { adb logcat -d -s CarMode:* CarMap:* | cut -c32- | grep -v onTaskInfoChanged; }
# Standard tasks: "id mode pkg"
std() {
    adb shell dumpsys activity activities | grep -E "^\s+\* Task\{.*type=standard" |
        sed -E 's/.*#([0-9]+) type=standard [AI]=([^ /]+).*mode=([a-z-]+).*/\1 \3 \2/' | sort -u
}
# The server's view of the session (dump): "<embedded task id> <slot bounds>", empty
# when there is no session or no embedded task.
# The nonce ties the answer to this request: a stopped client answers nothing, and an
# older dump line must not be taken for the current state.
session_state() {
    local nonce=$RANDOM$RANDOM
    c "dump:$nonce"; sleep 0.5
    adb logcat -d -s CarMode:* CarMap:* | grep -A3 "cmd dump:$nonce" |
        grep -m1 -E "session gen|no session|no host" |
        sed -nE 's/.*session gen=[0-9]+ bounds=Rect\(([^)]*)\) task=id=([0-9]+) .*/\2 \1/p'
}
# Tasks in the slot: 1 when exactly one test-app task is multi-window and it is the
# task the server embeds; 0 when there is none and the server embeds none. A
# multi-window task the server does not own (an escaped TaskView launch) is a mismatch.
slot() {
    local e mw
    e=$(session_state | cut -d' ' -f1)
    mw=$(std | grep multi-window | grep -v carmode | cut -d' ' -f1 | tr '\n' ' ' | xargs)
    if [ -z "$mw" ]; then
        [ -z "$e" ] && echo 0 || echo "embedded-$e-missing"
    elif [ "$mw" = "$e" ]; then
        echo 1
    else
        echo "mismatch(server=$e,multi-window=$mw)"
    fi
}
# WM bounds of a task, as "l, t - r, b" (the format of Rect.toString in dump).
wm_bounds() {
    adb shell dumpsys activity containers | grep -E "Task=$1 type=standard" | head -1 |
        sed -nE 's/.* bounds=\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\].*/\1, \2 - \3, \4/p'
}
# Test-app tasks outside the slot that are above the car screen (z-order, top first).
loose_above() {
    adb shell dumpsys activity activities | grep -E "^\s+\* Task\{.*type=standard" |
        sed -E 's/.*#([0-9]+) type=standard [AI]=([^ /]+).*mode=([a-z-]+).*/\1 \3 \2/' |
        awk '!seen[$1]++' | awk '/carmode/ {exit} $2 != "multi-window"' | grep -cE "$APPS"
}
# Removes test-app tasks left outside the slot (superseded escapes are kept behind).
drop_loose() {
    for t in $(std | grep -v multi-window | grep -E "$APPS" | cut -d' ' -f1); do
        adb shell am stack remove $t
    done
}
loose() { std | grep -v multi-window | grep -cE "$APPS"; }
fail=0
# Waits up to $1 seconds for the shell condition $2 to hold (cold starts, trampolines
# and adoptions take a variable time); returns its last status.
waitfor() {
    local deadline=$((SECONDS + $1))
    while ! eval "$2"; do
        [ $SECONDS -ge $deadline ] && return 1
        sleep 1
    done
}
# On a failure, keep the car mode log for it.
LOGDIR=${LOGDIR:-/tmp/carmode-suite}
mkdir -p "$LOGDIR"
check() { # name, condition result
    if [ "$2" = ok ]; then echo "PASS $1"; else
        echo "FAIL $1: $2"; fail=1; std | sed 's/^/    /'
        local f="$LOGDIR/$(echo "$1" | tr -c 'a-zA-Z0-9' '_').log"
        adb logcat -d -s CarMode:* CarMap:* > "$f"; echo "    log: $f"
    fi
}
car() { adb shell am start -n $CAR >/dev/null 2>&1; }
launcher() { adb shell am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -f 0x10200000 -n $1 >/dev/null 2>&1; }
tid() { std | grep "$1" | head -1 | cut -d' ' -f1; }
clean() { for t in $(std | grep -E "$APPS" | cut -d' ' -f1); do adb shell am stack remove $t; done; }

# The suite drives the car screen outside car mode (step 15): in car mode Home and the
# session tests behave differently and fail for that reason alone.
if adb shell dumpsys uimode | grep -q "mCarModeEnabled=true"; then
    echo "car mode is on: turn it off first"; exit 2
fi
# Test properties: their values before the run are restored on any exit (interrupt, adb
# failure). An unset property reads as "" and is restored as "" (= default).
PROPS="debug.isoline.carmap.release_poll_ms debug.isoline.carmap.any_app debug.isoline.carmap.adopt_delay_ms debug.isoline.carmap.deny"
declare -A SAVED
for p in $PROPS; do
    SAVED[$p]=$(adb shell getprop "$p" | tr -d '\r') || { echo "cannot read $p"; exit 2; }
done
restore() {
    trap - EXIT INT TERM
    for p in $PROPS; do adb shell "setprop $p '${SAVED[$p]}'"; done
}
trap 'restore; exit $fail' EXIT
trap 'echo interrupted; fail=130; exit' INT TERM
setp() { # property, value: fails the run when it does not stick
    adb shell "setprop $1 '$2'"
    [ "$(adb shell getprop "$1" | tr -d '\r')" = "$2" ] || { echo "cannot set $1"; fail=2; exit; }
}
setp debug.isoline.carmap.release_poll_ms 250
setp debug.isoline.carmap.adopt_delay_ms 0
setp debug.isoline.carmap.deny ""
# Jelly, Etar and Files are not navigators: let any app into the slot for the tests.
setp debug.isoline.carmap.any_app 1
adb logcat -b crash -c
clean; car; sleep 4; c collapse; sleep 1

# 1 start into slot
clr; c start:org.lineageos.jelly; sleep 4
check "start jelly in slot" "$([ "$(slot)" = 1 ] && [ "$(loose)" = 0 ] && echo ok || echo "slot=$(slot) loose=$(loose)")"

# 2 expand/collapse/rapid toggles, no leftover layers
c expand; sleep 1.5; c collapse; sleep 1.5; c toggle; sleep 0.1; c toggle; sleep 0.1; c toggle; sleep 2
c collapse; sleep 1.5
n=$(adb shell dumpsys SurfaceFlinger --list | grep -c "CarMap fade")
check "animations leave no layers" "$([ "$n" = 0 ] && echo ok || echo "layers=$n")"

# 3 rotation reconcile
bounds_ok() {
    local st id want
    st=$(session_state); id=${st%% *}; want=${st#* }
    [ -n "$id" ] && [ "$(wm_bounds "$id")" = "$want" ]
}
rotation_check() { # name
    waitfor 10 bounds_ok
    local st id want have
    st=$(session_state); id=${st%% *}; want=${st#* }; have=$(wm_bounds "$id")
    check "$1" "$([ -n "$id" ] && [ "$have" = "$want" ] && echo ok || echo "task=$id wm=$have slot=$want")"
}
for i in 1 2 3; do
    c orient:land; sleep 1; rotation_check "rotation landscape $i"
    c orient:port; sleep 1; rotation_check "rotation portrait $i"
done

# 4 external launch from launcher while the car screen is in the background
adb shell input keyevent HOME; sleep 2; clr; launcher org.lineageos.jelly/.MainActivity; sleep 4
check "external launch raises the car screen" "$(L | grep -q 'external launch' && [ "$(slot)" = 1 ] && [ "$(loose)" = 0 ] && echo ok || echo no)"
c collapse; sleep 1.5

# 5 swipe-away + launcher re-adoption
for i in 1 2 3; do
    adb shell input keyevent HOME; sleep 2; adb shell am stack remove $(tid jelly); sleep 2; clr
    launcher org.lineageos.jelly/.MainActivity; sleep 8
    check "slot app re-adopted $i" "$([ "$(slot)" = 1 ] && [ "$(loose)" = 0 ] && echo ok || echo "slot=$(slot) loose=$(loose)")"
    c collapse; sleep 1.5
done

# 6 Files trampoline x3
for i in 1 2 3; do
    c start:org.lineageos.jelly; sleep 3; adb shell am force-stop com.android.documentsui
    c start:com.android.documentsui
    waitfor 15 'std | grep multi-window | grep -q documentsui && [ "$(slot)" = 1 ]'
    check "trampoline $i" "$(std | grep multi-window | grep -q documentsui && [ "$(slot)" = 1 ] && [ "$(loose)" = 0 ] && echo ok || echo "slot=$(slot) loose=$(loose)")"
done

# 7 same package MULTIPLE_TASK
c start:org.lineageos.jelly; sleep 4; c start:org.lineageos.jelly:multi; sleep 5
check "same pkg multi replaces" "$([ "$(slot)" = 1 ] && [ "$(loose)" = 0 ] && echo ok || echo "slot=$(slot) loose=$(loose)")"

# 8 rapid starts (x3)
for i in 1 2 3; do
    adb shell am force-stop com.android.documentsui
    adb shell "$B start:org.lineageos.etar >/dev/null; $B start:com.android.documentsui >/dev/null; $B start:org.lineageos.jelly >/dev/null; $B start:org.lineageos.etar >/dev/null"
    sleep 10
    check "rapid starts $i" "$(std | grep multi-window | grep -q etar && [ "$(slot)" = 1 ] && [ "$(loose_above)" = 0 ] && echo ok || echo "slot=$(slot) above=$(loose_above)")"
    drop_loose
done

# 9 rapid starts ending with a trampoline
adb shell am force-stop com.android.documentsui
adb shell "$B start:org.lineageos.jelly >/dev/null; $B start:org.lineageos.etar >/dev/null; $B start:com.android.documentsui >/dev/null"
sleep 10
check "rapid starts -> trampoline" "$(std | grep multi-window | grep -q documentsui && [ "$(slot)" = 1 ] && [ "$(loose_above)" = 0 ] && echo ok || echo "slot=$(slot) above=$(loose_above)")"
drop_loose

# 10 remove
c remove; sleep 3
check "remove" "$([ "$(slot)" = 0 ] && [ "$(loose)" = 0 ] && echo ok || echo "slot=$(slot) loose=$(loose)")"

# 10a remove on an empty slot, then start (the TaskView must stay registered)
c remove; sleep 2; c start:org.lineageos.jelly; sleep 5
check "remove empty, then start" "$([ "$(slot)" = 1 ] && [ "$(loose)" = 0 ] && echo ok || echo "slot=$(slot) loose=$(loose)")"
c remove; sleep 3

# 10b start, immediate remove (cancels the launch in flight), then start again (x3)
for i in 1 2 3; do
    adb shell am force-stop org.lineageos.jelly
    adb shell "$B start:org.lineageos.jelly >/dev/null; $B remove >/dev/null"; sleep 5
    check "start+remove $i" "$([ "$(slot)" = 0 ] && [ "$(loose)" = 0 ] && echo ok || echo "slot=$(slot) loose=$(loose)")"
    c start:org.lineageos.etar; sleep 5
    check "start after cancel $i" "$(std | grep multi-window | grep -q etar && [ "$(loose)" = 0 ] && echo ok || echo "slot=$(slot) loose=$(loose)")"
    c remove; sleep 3
done

# 10c start of an app that already runs fullscreen (adoption), immediate remove: the
# adoption must be cancelled (the app stays fullscreen, the slot stays empty)
c refill:off; c start:org.lineageos.jelly; sleep 4; c remove; sleep 3
launcher org.lineageos.etar/com.android.calendar.AllInOneActivity; sleep 4
car; sleep 3
setp debug.isoline.carmap.adopt_delay_ms 1500
adb shell "$B start:org.lineageos.etar >/dev/null; sleep 0.5; $B remove >/dev/null"; sleep 4
check "adoption cancelled by remove" "$([ "$(slot)" = 0 ] && std | grep -v multi-window | grep -q etar && echo ok || echo "slot=$(slot) loose=$(loose)")"
setp debug.isoline.carmap.adopt_delay_ms 0
drop_loose; c refill:on; sleep 1

# 10d trampoline start, immediate remove: the escaped task must not be adopted into the
# slot afterwards (the adoption window ends with the remove), nor cover the car screen.
# Without refill: the car screen coming back would start the last app again on purpose.
c refill:off
for i in 1 2 3; do
    adb shell am force-stop com.android.documentsui
    adb shell "$B start:com.android.documentsui >/dev/null; $B remove >/dev/null"; sleep 7
    check "trampoline start+remove $i" "$([ "$(slot)" = 0 ] && [ "$(loose_above)" = 0 ] && echo ok || echo "slot=$(slot) above=$(loose_above)")"
    drop_loose; c start:org.lineageos.jelly; sleep 4
done
c refill:on

# 10e slot policy (deny = "not a navigator" even with any_app): the server rejects a start
# the client let through; an embedded task that stops being allowed moves out of the slot
# to fullscreen, on top; it is not adopted back
c refill:off; c remove; sleep 3; drop_loose
setp debug.isoline.carmap.deny org.lineageos.etar
clr; c start:org.lineageos.etar; sleep 4
check "server rejects a non-navigator" "$(L | grep -q 'etar is not a navigator' && [ "$(slot)" = 0 ] && [ "$(loose)" = 0 ] && echo ok || echo "slot=$(slot) loose=$(loose)")"
setp debug.isoline.carmap.deny ""
c start:org.lineageos.etar; sleep 5
setp debug.isoline.carmap.deny org.lineageos.etar
clr; c expand; sleep 4
top_etar() { adb shell dumpsys activity activities | grep -E "^\s+\* Task\{.*type=standard" | head -1 | grep -q 'etar.*fullscreen'; }
check "disallowed task moved out" "$(L | grep -q 'not allowed in the slot' && [ "$(slot)" = 0 ] && std | grep -q 'fullscreen .*org.lineageos.etar' && top_etar && echo ok || echo "slot=$(slot) loose=$(loose)")"
launcher org.lineageos.etar/com.android.calendar.AllInOneActivity; sleep 4
check "moved-out task not re-adopted" "$([ "$(slot)" = 0 ] && std | grep -q 'fullscreen .*org.lineageos.etar' && echo ok || echo "slot=$(slot) loose=$(loose)")"
setp debug.isoline.carmap.deny ""
c collapse; sleep 1.5; drop_loose; c refill:on; c start:org.lineageos.jelly; sleep 4

# 10f lost launch (step 21): Shell gives up on a launch and no task comes (the task went to
# another TaskView's launch, e.g. a released session's for a single-task navigator).
# SystemUI starts it again once, after the launch's adoption window, in a fresh TaskView;
# not a second time; not after a remove. Hook: every new value of lose_launch loses the
# next launch.
c refill:off; c remove; sleep 3; drop_loose
# Not restored at the end (not in PROPS): every value is acted on once, so the last one,
# already used, must stay; restoring an older one would lose the next real launch.
lose() { setp debug.isoline.carmap.lose_launch "t$RANDOM$RANDOM"; }
clr; lose; c start:org.lineageos.jelly
waitfor 15 '[ "$(slot)" = 1 ]'
check "lost launch started again" "$(L | grep -q 'launch of org.lineageos.jelly lost' && [ "$(slot)" = 1 ] && [ "$(loose)" = 0 ] && echo ok || echo "slot=$(slot) loose=$(loose)")"
c remove; sleep 3
clr; lose; c start:org.lineageos.jelly; sleep 2; lose; sleep 12
check "lost launch not retried twice" "$(L | grep -q 'lost again, not retrying' && [ "$(slot)" = 0 ] && [ "$(loose)" = 0 ] && echo ok || echo "slot=$(slot) loose=$(loose)")"
c start:org.lineageos.jelly; waitfor 10 '[ "$(slot)" = 1 ]'
check "start after a lost launch" "$([ "$(slot)" = 1 ] && [ "$(loose)" = 0 ] && echo ok || echo "slot=$(slot) loose=$(loose)")"
c remove; sleep 3
clr; lose; c start:org.lineageos.jelly; sleep 2; c remove; sleep 8
check "lost launch not retried after remove" "$(! L | grep -q 'starting it again' && [ "$(slot)" = 0 ] && [ "$(loose)" = 0 ] && echo ok || echo "slot=$(slot) loose=$(loose)")"
clr; lose; c start:org.lineageos.jelly; sleep 2; c start:org.lineageos.etar; sleep 10
check "newer start wins over a lost launch" "$(! L | grep -q 'starting it again' && std | grep multi-window | grep -q etar && [ "$(slot)" = 1 ] && [ "$(loose)" = 0 ] && echo ok || echo "slot=$(slot) loose=$(loose)")"
c remove; sleep 3
c refill:on; c start:org.lineageos.jelly; sleep 5

# 11 start + immediate release (x5), then resume re-creates
for i in 1 2 3 4 5; do
    adb shell am force-stop org.lineageos.jelly
    adb shell "$B start:org.lineageos.jelly >/dev/null; $B release >/dev/null"; sleep 4
    check "start+release $i" "$([ "$(slot)" = 0 ] && [ "$(loose)" = 0 ] && echo ok || echo "slot=$(slot) loose=$(loose)")"
    adb shell input keyevent HOME; sleep 1; car; sleep 4; c remove; sleep 2
done

# 12 release + immediate resume
c start:org.lineageos.jelly; sleep 4
adb shell "$B release >/dev/null; input keyevent HOME; am start -n $CAR >/dev/null"; sleep 6
check "release + resume refills" "$([ "$(slot)" = 1 ] && [ "$(loose)" = 0 ] && echo ok || echo "slot=$(slot) loose=$(loose)")"

# 13 unbind -> service onDestroy, bind back
clr; c unbind; sleep 3
check "unbind releases" "$(L | grep -q 'release: service destroyed' && [ "$(slot)" = 0 ] && [ "$(loose)" = 0 ] && echo ok || echo "slot=$(slot) loose=$(loose)")"
c bind; sleep 5
check "bind refills" "$([ "$(slot)" = 1 ] && echo ok || echo "slot=$(slot)")"

# 14 client death
adb shell am force-stop org.isoline.carmode; sleep 4
check "client death" "$([ "$(slot)" = 0 ] && [ "$(loose)" = 0 ] && echo ok || echo "slot=$(slot) loose=$(loose)")"

# 15 SystemUI death -> refill
car; sleep 6; adb shell kill $(adb shell pidof com.android.systemui); sleep 14; unl; sleep 2; car; sleep 6
check "SystemUI death refill" "$([ "$(slot)" = 1 ] && [ "$(loose)" = 0 ] && echo ok || echo "slot=$(slot) loose=$(loose)")"

n=$(adb logcat -d -b crash | grep -c FATAL)
check "no crashes" "$([ "$n" = 0 ] && echo ok || echo "fatal=$n")"
[ $fail = 0 ] && echo "ALL PASS" || echo "SOME FAILED"
exit $fail
