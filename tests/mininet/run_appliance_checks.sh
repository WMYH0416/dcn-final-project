#!/bin/bash
# Run against the applications built from this submission on the course appliance.
set -eu
cd "$(dirname "$0")/../.."
case_name=${1:-all}
evidence_dir=${2:-"$PWD/build/acceptance"}
case "$case_name" in all|dual|diamond) ;; *) echo "Use all, dual, or diamond" >&2; exit 2 ;; esac
test "$(id -u)" -eq 0 || { echo "Run with sudo to create Mininet namespaces." >&2; exit 2; }
test -r FloodlightWithApps.jar || { echo "Build the application with ant clean dist first." >&2; exit 2; }
mkdir -p "$evidence_dir"
evidence_dir=$(cd "$evidence_dir" && pwd)
# The original appliance provides Mininet for Python 2.7; current packages use Python 3.
if command -v python >/dev/null && python -c "import mininet" 2>/dev/null; then
    mininet_python=python
else
    mininet_python=python3
fi
controller_pid=
stop_controller() {
    if [ -n "$controller_pid" ]; then
        kill "$controller_pid" 2>/dev/null || true
        wait "$controller_pid" 2>/dev/null || true
        controller_pid=
    fi
}
trap stop_controller EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
port_in_use() {
    ss -lnt | awk '$4 ~ /:6633$/ {seen=1} END {exit !seen}'
}
run_case() {
    local trial=$1 config=$2 result="$evidence_dir/$1"
    mkdir -p "$result"
    if port_in_use; then echo "Port 6633 already has a listener." >&2; return 1; fi
    java -Xmx384m -jar FloodlightWithApps.jar -cf "$config" > "$result/controller.log" 2>&1 &
    controller_pid=$!
    for ((i=0; i<120; i++)); do
        if ! kill -0 "$controller_pid" 2>/dev/null; then cat "$result/controller.log" >&2; return 1; fi
        if port_in_use; then break; fi
        sleep 1
    done
    port_in_use || { echo "Floodlight did not listen on 6633." >&2; return 1; }
    if [ "$trial" = dual ]; then
        "$mininet_python" -u tests/mininet/dual_ingress.py --output-dir "$result" > "$result/test.log" 2>&1 || { cat "$result/test.log"; return 1; }
    else
        "$mininet_python" -u tests/mininet/diamond_recovery.py --controller-port 6633 --output-dir "$result" > "$result/test.log" 2>&1 || { cat "$result/test.log"; return 1; }
    fi
    cat "$result/test.log"
    stop_controller
}
if [ "$case_name" != diamond ]; then run_case dual loadbalancer.prop; fi
if [ "$case_name" != dual ]; then run_case diamond l3routing.prop; fi
