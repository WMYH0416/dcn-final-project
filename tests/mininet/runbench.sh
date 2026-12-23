#!/bin/bash
set -euo pipefail
cd /tmp/dcn-bench
mode=$1
screen=77
export DISPLAY=:$screen
Xvfb "$DISPLAY" -screen 0 1160x690x24 -nolisten tcp >xvfb.log 2>&1 &
xpid=$!
trap 'kill "$xpid" 2>/dev/null || true' EXIT
for i in $(seq 1 30); do test -S /tmp/.X11-unix/X$screen && break; sleep 0.1; done
rm -f "$mode.status"
xterm -geometry 110x33+6+6 -fa 'DejaVu Sans Mono' -fs 13 -fg '#e4e9ed' -bg '#14202b' -xrm 'XTerm*scrollBar:false' -e bash -c '
    cd /tmp/dcn-bench
    set -o pipefail
    script=bench.py
    test "$1" != extra || script=extra.py
    timeout 200s /usr/bin/python3 -u "$script" "$1" 2>&1 | tee "$1.log"
    echo "${PIPESTATUS[0]}" > "$1.status"
    sleep 5
' bash "$mode" >xterm.log 2>&1 &
term=$!
for i in $(seq 1 215); do
    test ! -e "$mode.status" || break
    kill -0 "$term" || { cat xterm.log; exit 1; }
    sleep 1
done
test -e "$mode.status"
scrot -z -o "$mode.png"
wait "$term"
cat "$mode.log"
exit "$(cat "$mode.status")"
