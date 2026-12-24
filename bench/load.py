"""Concurrent sessions: each one checks its own file back to back with new content every round.

usage: bench/load.py <worktree> [--files bench/files.txt] [--sessions 1,2,4,6,8,10] [--seconds 20] [--think-ms 0]
Files are read from the worktree and never written. Prints one table row per session count.
"""
import argparse
import os
import statistics
import subprocess
import threading
import time

import client

parser = argparse.ArgumentParser()
parser.add_argument("worktree")
parser.add_argument("--files", default=os.path.join(os.path.dirname(os.path.abspath(__file__)), "files.txt"))
parser.add_argument("--sessions", default="1,2,4,6,8,10")
parser.add_argument("--seconds", type=float, default=20)
parser.add_argument("--think-ms", type=float, default=0)
arguments = parser.parse_args()

paths = [os.path.join(arguments.worktree, line.strip()) for line in open(arguments.files) if line.strip() and not line.startswith("#")]
contents = {path: open(path).read() for path in paths}
client.start()
pid = client.worker_pid()


def stage(sessions):
    lock = threading.Lock()
    wall = []
    run = {}
    total = {}
    problems = {}
    cpu = []
    gate = threading.Event()
    deadline = [0.0]

    def session(index):
        path = paths[index % len(paths)]
        original = contents[path]
        round_number = 0
        gate.wait()
        while time.time() < deadline[0]:
            round_number += 1
            begin = time.perf_counter()
            reply = client.check(path, original + "\n// load %d %d %d %d\n" % (os.getpid(), sessions, index, round_number))
            elapsed = (time.perf_counter() - begin) * 1000
            with lock:
                wall.append(elapsed)
                for analysis in reply.get("analyses", []):
                    name = analysis["analyzer"]
                    run.setdefault(name, []).append(analysis["runMicros"] / 1000)
                    total.setdefault(name, []).append(analysis["totalMicros"] / 1000)
                    if analysis["outcome"] != "OK":
                        key = "%s %s %s" % (name, analysis["outcome"], (analysis.get("note") or "")[:60])
                        problems[key] = problems.get(key, 0) + 1
            if arguments.think_ms:
                time.sleep(arguments.think_ms / 1000)

    def sample():
        gate.wait()
        while time.time() < deadline[0]:
            value = subprocess.run(["ps", "-o", "%cpu=", "-p", pid], capture_output=True, text=True).stdout.strip()
            if value:
                cpu.append(float(value))
            time.sleep(0.5)

    for index in range(sessions):
        path = paths[index % len(paths)]
        client.check(path, contents[path] + "\n// warm %d %d\n" % (os.getpid(), sessions))
    threads = [threading.Thread(target=session, args=(index,)) for index in range(sessions)] + [threading.Thread(target=sample)]
    for thread in threads:
        thread.start()
    begin = time.time()
    deadline[0] = begin + arguments.seconds
    gate.set()
    for thread in threads:
        thread.join()
    elapsed = time.time() - begin
    cells = ["%d" % sessions, "%.1f" % (len(wall) / elapsed)]
    cells.append("%.0f / %.0f / %.0f" % (statistics.median(wall), client.percentile(wall, 0.9), client.percentile(wall, 0.99)))
    for analyzer in client.ANALYZERS:
        values = total.get(analyzer, [0.0])
        cells.append("%.0f / %.0f (%.0f)" % (statistics.median(values), client.percentile(values, 0.9), statistics.median(run.get(analyzer, [0.0]))))
    cells.append("%.1f" % (statistics.mean(cpu) / 100 if cpu else 0))
    used, committed, metaspace = client.memory()
    cells.append("%d / %d" % (used, metaspace))
    print("| " + " | ".join(cells) + " |", flush=True)
    for key, count in sorted(problems.items(), key=lambda item: -item[1])[:5]:
        print("<!-- %d x %s -->" % (count, key), flush=True)


print("| Sessions | Checks/s | Wall p50 / p90 / p99 ms | ktlint | detekt | detekt-tr | lint | CPU cores | Heap / metaspace MB |")
print("|---|---|---|---|---|---|---|---|---|")
for count in [int(value) for value in arguments.sessions.split(",")]:
    stage(count)
print("\nPer analyzer: p50 / p90 ms from request to result, with the p50 inside the analyzer in parentheses.")
