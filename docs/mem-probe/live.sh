#!/usr/bin/env bash
# From the checkout root after ./gradlew :cli:dist. Requires a usable Linux memory PMU.
set -euo pipefail
tool=cli/build/instructive/bin/instructive
src=docs/mem-probe
work=$(mktemp -d)
echo "Results in $work"
jdk=${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}
"$jdk/bin/javac" --release 17 -g:none -d "$work" "$src/Chase.java" "$src/Mixed.java"
cc -O2 -g0 -fPIC -shared -I"$jdk/include" -I"$jdk/include/linux" "$src/walk.c" -o "$work/libwalk.so"
"$jdk/bin/java" -cp "$work" Mixed "$work/libwalk.so" \
    > "$work/jvm.log" 2>&1 &
pid=$!
trap 'kill "$pid" 2>/dev/null || true' EXIT
sleep 1
"$tool" mem events "$pid"
"$tool" record "$pid" -d 4s -o "$work/mixed.rec" --mem --detach
"$tool" mem "$work/mixed.rec" -t load -s code,mem --top 10
"$tool" profile "$work/mixed.rec" Chase.chase --mem
"$tool" status "$pid"
