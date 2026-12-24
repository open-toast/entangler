#!/bin/sh
# Restarts the worker under each set of JVM settings and runs the load benchmark against it, then restores the defaults.
#   bench/jvm.sh <worktree> <sessions> <seconds> <think ms> "<label>;<heap>;<gc flags>;<other java flags>;<threads>"...
# An empty field leaves the launcher's default. Example:
#   bench/jvm.sh ~/checkout 1,10 20 0 "default;;;;" "3g;3g;;;" "zgc;3g;-XX:+UseZGC;;"
home=$(cd "$(dirname "$0")/.." && pwd)
worktree=$1
sessions=$2
seconds=$3
think=$4
shift 4
for spec in "$@"; do
    label=$(printf '%s' "$spec" | cut -d';' -f1)
    heap=$(printf '%s' "$spec" | cut -d';' -f2)
    collector=$(printf '%s' "$spec" | cut -d';' -f3)
    flags=$(printf '%s' "$spec" | cut -d';' -f4)
    threads=$(printf '%s' "$spec" | cut -d';' -f5)
    "$home/bin/entangler" stop >/dev/null 2>&1
    sleep 2
    env ${heap:+"ENTANGLER_HEAP=$heap"} ${collector:+"ENTANGLER_GC=$collector"} ${flags:+"ENTANGLER_JAVA_OPTS=$flags"} ${threads:+"ENTANGLER_THREADS=$threads"} \
        "$home/bin/entangler" start || continue
    printf '\n### %s\n\n' "$label"
    python3 "$home/bench/load.py" "$worktree" --sessions "$sessions" --seconds "$seconds" --think-ms "$think"
done
"$home/bin/entangler" stop >/dev/null 2>&1
sleep 2
"$home/bin/entangler" start
