"""Concurrent stops: several sessions end a turn at the same moment, each running the repository checks on its worktree.

usage: bench/stops.py <worktree>... [--sessions 1,2,4,6,8,10] [--rounds 8] [--busy 0] [--files bench/files.txt]
Session i stops in worktree i modulo the number given, so list as many worktrees as the largest session count to give each
session its own. With --busy N, N other sessions check files from the first worktree back to back meanwhile, as bench/load.py
does, and the table shows what their checks took while stops were running against what they took before. Nothing is written.
Prints one table row per session count.
"""
import argparse
import os
import re
import statistics
import threading
import time

import client

parser = argparse.ArgumentParser()
parser.add_argument("worktrees", nargs="+")
parser.add_argument("--sessions", default="1,2,4,6,8,10")
parser.add_argument("--rounds", type=int, default=8)
parser.add_argument("--busy", type=int, default=0)
parser.add_argument("--files", default=os.path.join(os.path.dirname(os.path.abspath(__file__)), "files.txt"))
arguments = parser.parse_args()

paths = [os.path.join(arguments.worktrees[0], line.strip()) for line in open(arguments.files) if line.strip() and not line.startswith("#")]
contents = {path: open(path).read() for path in paths}
client.start()
salt = "%d %d" % (os.getpid(), time.time_ns())


def busy(index, halt, stopping, quiet, during):
    path = paths[index % len(paths)]
    round_number = 0
    while not halt.is_set():
        round_number += 1
        loud = stopping.is_set()
        begin = time.perf_counter()
        client.check(path, contents[path] + "\n// stops %s %d %d %d\n" % (salt, index, round_number, time.time_ns()))
        elapsed = (time.perf_counter() - begin) * 1000
        if loud and stopping.is_set():
            during.append(elapsed)
        elif not loud and not stopping.is_set():
            quiet.append(elapsed)


def stage(sessions):
    wall = []
    inside = []
    slowest = {}
    problems = set()
    lock = threading.Lock()

    def stop(index, gate):
        worktree = arguments.worktrees[index % len(arguments.worktrees)]
        gate.wait()
        begin = time.perf_counter()
        reply = client.command("repo-check", worktree)
        elapsed = (time.perf_counter() - begin) * 1000
        lines = reply.splitlines()
        summary = re.match(r"repo-check (\S+) ([\d.]+) ms, (\d+) findings(.*)", lines[0]) if lines else None
        with lock:
            if summary is None or summary.group(1) != "OK" or summary.group(4):
                problems.add(lines[0] if lines else "no reply")
                return
            wall.append(elapsed)
            inside.append(float(summary.group(2)))
            check = re.match(r"\s+([\d.]+) ms\s+(.+)", lines[1]) if len(lines) > 1 else None
            if check:
                slowest.setdefault(check.group(2), []).append(float(check.group(1)))

    halt = threading.Event()
    stopping = threading.Event()
    quiet = []
    during = []
    background = [threading.Thread(target=busy, args=(index, halt, stopping, quiet, during)) for index in range(arguments.busy)]
    for thread in background:
        thread.start()
    for _ in range(arguments.rounds):
        if background:
            time.sleep(2)
        gate = threading.Event()
        threads = [threading.Thread(target=stop, args=(index, gate)) for index in range(sessions)]
        for thread in threads:
            thread.start()
        stopping.set()
        gate.set()
        for thread in threads:
            thread.join()
        stopping.clear()
    halt.set()
    for thread in background:
        thread.join()
    name, times = max(slowest.items(), key=lambda item: len(item[1])) if slowest else ("", [0.0])
    cells = ["%d" % sessions, "%d" % arguments.busy]
    cells.append("%.0f / %.0f / %.0f" % (statistics.median(wall), client.percentile(wall, 0.9), max(wall)) if wall else "none")
    cells.append("%.0f" % statistics.median(inside) if inside else "none")
    cells.append("%s %.0f" % (name, statistics.median(times)))
    if quiet and during:
        cells.append("%.0f / %.0f" % (statistics.median(quiet), client.percentile(quiet, 0.9)))
        cells.append("%.0f / %.0f" % (statistics.median(during), client.percentile(during, 0.9)))
    else:
        cells += ["", ""]
    print("| " + " | ".join(cells) + " |", flush=True)
    for problem in sorted(problems)[:5]:
        print("<!-- %s -->" % problem[:200], flush=True)


for worktree in arguments.worktrees:
    client.command("repo-check", worktree)
print("| Stops at once | Sessions checking files | Wall p50 / p90 / max ms | Inside the worker p50 ms | Slowest check, p50 ms | File checks before, p50 / p90 ms | File checks during, p50 / p90 ms |")
print("|---|---|---|---|---|---|---|")
for count in [int(value) for value in arguments.sessions.split(",")]:
    stage(count)
