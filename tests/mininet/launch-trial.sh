#!/bin/bash
set -euo pipefail
cd /tmp/dcn-bench
mode=$1
config=l3routing.prop
test "$mode" != loadbalancer || config=loadbalancer.prop
./java8/bin/java -Xmx384m -jar FloodlightWithApps.jar -cf "$config" > "$mode-controller.log" 2>&1 &
controller=$!
trap 'kill "$controller" 2>/dev/null || true; wait "$controller" || true' EXIT
for i in $(seq 1 24); do
    if ss -lnt | grep -Eq ':6633[[:space:]]'; then break; fi
    kill -0 "$controller" || { tail -45 "$mode-controller.log"; exit 1; }
    sleep .5
done
bash runbench.sh "$mode"
