"""One session: checks one file over and over with a new trailing comment each round and reports warm latency.

usage: bench/latency.py <file in a registered worktree> [rounds]
The second half of the rounds is measured. The file on disk is only read.
"""
import os
import statistics
import sys
import time

import client

path = os.path.abspath(sys.argv[1])
rounds = int(sys.argv[2]) if len(sys.argv) > 2 else 80
original = open(path).read()
client.start()

run = {}
total = {}
plan = []
wall = []
unexpected = 0
for index in range(rounds):
    begin = time.perf_counter()
    reply = client.check(path, original + "\n// bench %d %d\n" % (os.getpid(), index))
    elapsed = (time.perf_counter() - begin) * 1000
    if index < rounds // 2:
        continue
    wall.append(elapsed)
    plan.append(reply["planMicros"] / 1000)
    for analysis in reply["analyses"]:
        if analysis["outcome"] != "OK" or analysis["cached"]:
            unexpected += 1
            if unexpected <= 3:
                print("unexpected:", analysis, file=sys.stderr)
        run.setdefault(analysis["analyzer"], []).append(analysis["runMicros"] / 1000)
        total.setdefault(analysis["analyzer"], []).append(analysis["totalMicros"] / 1000)

print("| Step | p50 | p90 | min |")
print("|---|---|---|---|")
for analyzer in client.ANALYZERS:
    if analyzer in run:
        values = run[analyzer]
        print("| %s | %.1f ms | %.1f ms | %.1f ms |" % (analyzer, statistics.median(values), client.percentile(values, 0.9), min(values)))
print("| plan (before any analyzer starts) | %.2f ms | %.2f ms | %.2f ms |" % (statistics.median(plan), client.percentile(plan, 0.9), min(plan)))
print("| wall, all analyzers, client side | %.1f ms | %.1f ms | %.1f ms |" % (statistics.median(wall), client.percentile(wall, 0.9), min(wall)))
if unexpected:
    print("\n%d analyses were not a fresh OK" % unexpected)
used, committed, metaspace = client.memory()
print("\nheap %d MB used of %d MB committed, metaspace %d MB" % (used, committed, metaspace))
