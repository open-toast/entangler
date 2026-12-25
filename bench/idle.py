"""One session that pauses between edits: what a check costs after the worker has been idle.

usage: bench/idle.py <file in a worktree> [--gaps 0,2,10,70,150] [--rounds 3] [--collections 0] [--warm 150] [--settle 3]
After a warm-up, waits each gap and then checks the file once with new content, followed by --settle checks back to back. With
--collections N, runs N full collections spread over each gap, which drops softly referenced caches the way a long idle period
does. The file on disk is only read.
"""
import argparse
import os
import statistics
import subprocess
import time

import client

parser = argparse.ArgumentParser()
parser.add_argument("file")
parser.add_argument("--gaps", default="0,2,10,70,150")
parser.add_argument("--rounds", type=int, default=3)
parser.add_argument("--collections", type=int, default=0)
parser.add_argument("--warm", type=int, default=150)
parser.add_argument("--settle", type=int, default=3)
arguments = parser.parse_args()

path = os.path.abspath(arguments.file)
original = open(path).read()
client.start()
pid = client.worker_pid()
jcmd = os.path.join(os.path.dirname(subprocess.run(["ps", "-o", "comm=", "-p", pid], capture_output=True, text=True).stdout.strip()), "jcmd")
counter = [0]


def check():
    counter[0] += 1
    begin = time.perf_counter()
    reply = client.check(path, original + "\n// idle %d %d\n" % (os.getpid(), counter[0]))
    wall = (time.perf_counter() - begin) * 1000
    return wall, {analysis["analyzer"]: analysis["runMicros"] / 1000 for analysis in reply.get("analyses", [])}


def wait(gap):
    if not arguments.collections:
        time.sleep(gap)
        return
    pause = gap / (arguments.collections + 1)
    for _ in range(arguments.collections):
        time.sleep(pause)
        subprocess.run([jcmd, pid, "GC.run"], capture_output=True)
    time.sleep(pause)


for _ in range(arguments.warm):
    check()
analyzers = client.analyzers(path, original)
print("| Idle before the check | Wall ms | " + " | ".join(analyzers) + " |")
print("|---|---|" + "---|" * len(analyzers))
for gap in [float(value) for value in arguments.gaps.split(",")]:
    walls = []
    inside = {}
    for _ in range(arguments.rounds):
        wait(gap)
        wall, run = check()
        walls.append(wall)
        for analyzer, value in run.items():
            inside.setdefault(analyzer, []).append(value)
        for _ in range(arguments.settle):
            check()
    cells = ["%g s" % gap, " / ".join("%.0f" % value for value in walls)]
    cells += ["%.0f" % statistics.median(inside.get(analyzer, [0.0])) for analyzer in analyzers]
    print("| " + " | ".join(cells) + " |", flush=True)
used, committed, metaspace = client.memory()
print("\nWall: each round. Analyzers: median ms inside the analyzer. Heap %d MB used of %d MB committed, resident %d MB." % (used, committed, client.resident()))
