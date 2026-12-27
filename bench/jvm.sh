#!/bin/sh
# Restarts the worker under each set of JVM options and runs the load benchmark against it, then restores the defaults.
#   bench/jvm.sh <worktree> <sessions> <seconds> <think ms> "<label>;<JVM options>"...
# The options go to the worker as ENTANGLER_OPTS, after its defaults. An empty field leaves the launcher's default. Example:
#   bench/jvm.sh ~/checkout 1,10 20 0 "default;" "3g;-Xms3g -Xmx3g" "24 threads;-Djdk.virtualThreadScheduler.parallelism=24"
# Runs the bench program: ./gradlew :bench:installDist
home=$(cd "$(dirname "$0")/.." && pwd)
worktree=$1
sessions=$2
seconds=$3
think=$4
shift 4
for spec in "$@"; do
    label=$(printf '%s' "$spec" | cut -d';' -f1)
    options=$(printf '%s' "$spec" | cut -d';' -f2)
    "$home/bin/entangle" stop >/dev/null 2>&1
    sleep 2
    env ${options:+"ENTANGLER_OPTS=$options"} "$home/bin/entangle" start || continue
    printf '\n### %s\n\n' "$label"
    "$home/bench/build/install/bench/bin/bench" load "$worktree" --sessions "$sessions" --seconds "$seconds" --think-ms "$think"
done
"$home/bin/entangle" stop >/dev/null 2>&1
sleep 2
"$home/bin/entangle" start
