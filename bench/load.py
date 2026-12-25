"""Concurrent sessions: each one checks its own file with new content every round.

usage: bench/load.py <worktree> [--files bench/files.txt] [--sessions 1,2,4,6,8,10] [--seconds 20] [--think-ms 0]
           [--warm-seconds 40] [--alone-seconds 3]
Session i checks file i of the list. Files are read from the worktree and never written.

1. Warm-up, unmeasured: the largest session count, back to back. Under 40 s the worker's JIT compiler is still catching up when
   measurement starts, which shows as a slow tail in the first row.
2. Alone: each file is checked back to back with nothing else running, to learn what it costs without company.
3. One table row per session count. With --think-ms, each session waits between checks for a random time around that value, and
   sessions start at random offsets, so they are not in step.

Slowdown is a session's median wall time divided by the median for the same file alone, so it shows what company and think time
cost whatever the mix of files. Processor time is what the worker used in the row divided by what the same checks used alone:
near 1 while slowdown rises means checks are waiting, and rising with it means they are running slower.
"""
import argparse
import os
import random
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
parser.add_argument("--warm-seconds", type=float, default=40)
parser.add_argument("--alone-seconds", type=float, default=3)
arguments = parser.parse_args()

paths = [os.path.join(arguments.worktree, line.strip()) for line in open(arguments.files) if line.strip() and not line.startswith("#")]
contents = {path: open(path).read() for path in paths}
client.start()
pid = client.worker_pid()
wired = set().union(*(client.analyzers(path, contents[path]) for path in paths))
analyzers = [name for name in client.ANALYZERS if name in wired]


def cpu_seconds():
    """Processor time the worker has used so far."""
    value = subprocess.run(["ps", "-o", "time=", "-p", pid], capture_output=True, text=True).stdout.strip()
    days, _, clock = value.rpartition("-")
    seconds = 0.0
    for part in clock.split(":"):
        seconds = seconds * 60 + float(part)
    return seconds + (int(days) * 86400 if days else 0)


def stage(indexes, seconds, think_ms):
    """Runs one session per index for the given time. Returns wall times per session and a summary of the stage."""
    salt = "%d %d" % (os.getpid(), time.time_ns())
    lock = threading.Lock()
    wall = {index: [] for index in indexes}
    run = {}
    total = {}
    problems = {}
    gate = threading.Event()
    deadline = [0.0]

    def session(index):
        path = paths[index % len(paths)]
        original = contents[path]
        pace = random.Random(index)
        round_number = 0
        gate.wait()
        if think_ms:
            time.sleep(pace.uniform(0, think_ms) / 1000)
        while time.time() < deadline[0]:
            round_number += 1
            begin = time.perf_counter()
            reply = client.check(path, original + "\n// load %s %d %d\n" % (salt, index, round_number))
            elapsed = (time.perf_counter() - begin) * 1000
            with lock:
                wall[index].append(elapsed)
                for analysis in reply.get("analyses", []):
                    name = analysis["analyzer"]
                    run.setdefault(name, []).append(analysis["runMicros"] / 1000)
                    total.setdefault(name, []).append(analysis["totalMicros"] / 1000)
                    if analysis["outcome"] != "OK":
                        key = "%s %s %s" % (name, analysis["outcome"], (analysis.get("note") or "")[:60])
                        problems[key] = problems.get(key, 0) + 1
            if think_ms:
                time.sleep(pace.uniform(0.5, 1.5) * think_ms / 1000)

    for index in indexes:
        path = paths[index % len(paths)]
        client.check(path, contents[path] + "\n// warm %s\n" % salt)
    threads = [threading.Thread(target=session, args=(index,)) for index in indexes]
    for thread in threads:
        thread.start()
    collecting = client.gc_millis()
    used = cpu_seconds()
    begin = time.time()
    deadline[0] = begin + seconds
    gate.set()
    for thread in threads:
        thread.join()
    elapsed = time.time() - begin
    summary = {
        "elapsed": elapsed,
        "cores": (cpu_seconds() - used) / elapsed,
        "collecting": (client.gc_millis() - collecting) / (elapsed * 10),
        "run": run,
        "total": total,
        "problems": problems,
    }
    return wall, summary


def row(sessions, alone, alone_cpu):
    wall, summary = stage(range(sessions), arguments.seconds, arguments.think_ms)
    every = [value for values in wall.values() for value in values]
    slowdown = [statistics.median(values) / alone[index] for index, values in wall.items() if values and alone.get(index)]
    expected = sum(len(values) * alone_cpu.get(index, 0) for index, values in wall.items())
    cells = ["%d" % sessions, "%.1f" % (len(every) / summary["elapsed"])]
    cells.append("%.0f / %.0f / %.0f" % (statistics.median(every), client.percentile(every, 0.9), client.percentile(every, 0.99)))
    cells.append("%.2f / %.2f" % (statistics.median(slowdown), max(slowdown)) if slowdown else "")
    cells.append("%.2f" % (summary["cores"] * summary["elapsed"] / expected) if expected else "")
    for analyzer in analyzers:
        values = summary["total"].get(analyzer, [0.0])
        inside = summary["run"].get(analyzer, [0.0])
        cells.append("%.0f / %.0f (%.0f)" % (statistics.median(values), client.percentile(values, 0.9), statistics.median(inside)))
    cells.append("%.1f" % summary["cores"])
    cells.append("%.1f%%" % summary["collecting"])
    used, committed, metaspace = client.memory()
    cells.append("%d / %d / %d" % (used, metaspace, client.resident()))
    print("| " + " | ".join(cells) + " |", flush=True)
    for key, count in sorted(summary["problems"].items(), key=lambda item: -item[1])[:5]:
        print("<!-- %d x %s -->" % (count, key), flush=True)


counts = [int(value) for value in arguments.sessions.split(",")]
if arguments.warm_seconds:
    stage(range(max(counts)), arguments.warm_seconds, 0)
alone = {}
alone_cpu = {}
if arguments.alone_seconds:
    for index in range(max(counts)):
        wall, summary = stage([index], arguments.alone_seconds, 0)
        alone[index] = statistics.median(wall[index])
        alone_cpu[index] = summary["cores"] * summary["elapsed"] / len(wall[index])
    print("Alone, median wall ms per file: " + ", ".join("%.0f" % alone[index] for index in sorted(alone)))
    print("Alone, processor ms per check: " + ", ".join("%.0f" % (alone_cpu[index] * 1000) for index in sorted(alone_cpu)) + "\n")
columns = ["Sessions", "Checks/s", "Wall p50 / p90 / p99 ms", "Slowdown, median / worst session", "Processor time against alone"]
columns += analyzers + ["CPU cores", "GC pauses", "Heap / metaspace / resident MB"]
print("| " + " | ".join(columns) + " |")
print("|" + "---|" * len(columns))
for count in counts:
    row(count, alone, alone_cpu)
print("\nPer analyzer: p50 / p90 ms from request to result, with the p50 inside the analyzer in parentheses.")
