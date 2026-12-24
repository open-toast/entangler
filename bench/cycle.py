"""A steady workload to profile: checks every file of a list in turn, back to back, with content the worker has not seen.

usage: bench/cycle.py <worktree> [--files bench/files.txt] [--seconds 30] [--threads 1]
With one thread every analysis runs alone, so a profile taken meanwhile shows each analyzer without contention. Prints each
analyzer's time inside the analyzer per file and overall.
"""
import argparse
import os
import statistics
import threading
import time

import client

parser = argparse.ArgumentParser()
parser.add_argument("worktree")
parser.add_argument("--files", default=os.path.join(os.path.dirname(os.path.abspath(__file__)), "files.txt"))
parser.add_argument("--seconds", type=float, default=30)
parser.add_argument("--threads", type=int, default=1)
arguments = parser.parse_args()

paths = [os.path.join(arguments.worktree, line.strip()) for line in open(arguments.files) if line.strip() and not line.startswith("#")]
contents = {path: open(path).read() for path in paths}
client.start()
salt = "%d %d" % (os.getpid(), time.time_ns())
inside = {}
wall = []
lock = threading.Lock()
deadline = time.time() + arguments.seconds


def run(thread):
    round_number = 0
    while time.time() < deadline:
        path = paths[(thread + round_number) % len(paths)]
        round_number += 1
        begin = time.perf_counter()
        reply = client.check(path, contents[path] + "\n// cycle %s %d %d\n" % (salt, thread, round_number))
        elapsed = (time.perf_counter() - begin) * 1000
        with lock:
            wall.append(elapsed)
            for analysis in reply.get("analyses", []):
                inside.setdefault(analysis["analyzer"], {}).setdefault(path, []).append(analysis["runMicros"] / 1000)


threads = [threading.Thread(target=run, args=(index,)) for index in range(arguments.threads)]
for thread in threads:
    thread.start()
for thread in threads:
    thread.join()
print("%d checks in %.0f s on %d thread(s), wall p50 %.0f ms" % (len(wall), arguments.seconds, arguments.threads, statistics.median(wall)))
print("| Analyzer | Median ms inside, all files | By file |")
print("|---|---|---|")
for analyzer in client.ANALYZERS:
    by_file = inside.get(analyzer, {})
    every = [value for values in by_file.values() for value in values]
    if every:
        print("| %s | %.1f | %s |" % (analyzer, statistics.median(every), ", ".join("%.0f" % statistics.median(by_file[path]) for path in paths if path in by_file)))
