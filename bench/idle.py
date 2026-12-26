"""Sessions that pause between edits: what a check costs after the worker has been idle.

usage: bench/idle.py <file in a worktree>... [--gaps 0,2,10,70,150] [--rounds 3] [--collections 0] [--hooks 0] [--warm 4] [--settle 3]
After a warm-up, waits each gap and then checks each file once with new content, 2 s apart, followed by --settle passes back to
back. With --collections N, runs N full collections spread over each gap, which drops softly referenced caches the way a long
idle period does. With --hooks S, the event after a shell command arrives every S seconds of each gap, as it does while an agent
runs commands and edits nothing. The last column is how much compiled code the JVM held when the gap ended. The files on disk
are only read.
"""
import argparse
import json
import os
import re
import statistics
import subprocess
import time
import urllib.request

import client

PAUSE = 2

parser = argparse.ArgumentParser()
parser.add_argument("files", nargs="+")
parser.add_argument("--gaps", default="0,2,10,70,150")
parser.add_argument("--rounds", type=int, default=3)
parser.add_argument("--collections", type=int, default=0)
parser.add_argument("--hooks", type=float, default=0)
parser.add_argument("--warm", type=int, default=4)
parser.add_argument("--settle", type=int, default=3)
arguments = parser.parse_args()

paths = [os.path.abspath(file) for file in arguments.files]
originals = {path: open(path).read() for path in paths}
client.start()
pid = client.worker_pid()
jcmd = os.path.join(os.path.dirname(subprocess.run(["ps", "-o", "comm=", "-p", pid], capture_output=True, text=True).stdout.strip()), "jcmd")
worktree = subprocess.run(["git", "-C", os.path.dirname(paths[0]), "rev-parse", "--show-toplevel"], capture_output=True, text=True).stdout.strip()
url = "http://127.0.0.1:%s/hook/claude" % open(os.path.join(client.HOME, "var", "port")).read().strip()
counter = [0]


def check(path):
    counter[0] += 1
    begin = time.perf_counter()
    reply = client.check(path, originals[path] + "\n// idle %d %d\n" % (os.getpid(), counter[0]))
    wall = (time.perf_counter() - begin) * 1000
    return wall, {analysis["analyzer"]: analysis["runMicros"] / 1000 for analysis in reply.get("analyses", [])}


def sweep(pause):
    """Checks each file once, that long apart. Returns the wall times and each analyzer's times."""
    walls, inside = [], {}
    for index, path in enumerate(paths):
        if index:
            time.sleep(pause)
        wall, run = check(path)
        walls.append(wall)
        for analyzer, value in run.items():
            inside.setdefault(analyzer, []).append(value)
    return walls, inside


def collect():
    subprocess.run([jcmd, pid, "GC.run"], capture_output=True)


def shell():
    """The event after a shell command in the first file's worktree, as Claude Code sends it."""
    event = {"hook_event_name": "PostToolUse", "tool_name": "Bash", "tool_input": {"command": "ls"}, "session_id": "bench-idle-%d" % os.getpid(), "cwd": worktree}
    request = urllib.request.Request(url, data=json.dumps(event).encode(), headers={"Content-Type": "application/json"})
    urllib.request.urlopen(request, timeout=120).read()


def wait(gap):
    """Lets the gap pass, with the collections and the shell events asked for spread over it."""
    moments = [(gap * (index + 1) / (arguments.collections + 1), collect) for index in range(arguments.collections)]
    if arguments.hooks:
        moments += [(index * arguments.hooks, shell) for index in range(1, int(gap / arguments.hooks) + 1)]
    began = time.monotonic()
    for at, action in sorted(moments, key=lambda moment: moment[0]):
        time.sleep(max(0.0, began + at - time.monotonic()))
        action()
    time.sleep(max(0.0, began + gap - time.monotonic()))


def compiled():
    """How much compiled code the JVM holds, in MB."""
    listing = subprocess.run([jcmd, pid, "Compiler.codecache"], capture_output=True, text=True).stdout
    used = re.search(r"CodeCache: size=\d+Kb, used=(\d+)Kb", listing)
    return int(used.group(1)) // 1024 if used else 0


def spread(values):
    return "%.0f / %.0f" % (statistics.median(values), client.percentile(values, 0.9))


for _ in range(arguments.warm):
    sweep(0)
while " 0 jobs under way" not in client.status():
    time.sleep(0.5)
analyzers = client.analyzers(paths[0], originals[paths[0]])
print("| Idle before the checks | Wall ms (p50 / p90) | " + " | ".join(analyzers) + " | Compiled code |")
print("|---|---|" + "---|" * (len(analyzers) + 1))
for gap in [float(value) for value in arguments.gaps.split(",")]:
    walls, inside = [], {}
    for _ in range(arguments.rounds):
        wait(gap)
        code = compiled()
        measured, run = sweep(PAUSE)
        walls += measured
        for analyzer, values in run.items():
            inside.setdefault(analyzer, []).extend(values)
        for _ in range(arguments.settle):
            sweep(0)
    cells = ["%g s" % gap, spread(walls)] + [spread(inside.get(analyzer, [0.0])) for analyzer in analyzers] + ["%d MB" % code]
    print("| " + " | ".join(cells) + " |", flush=True)
used, committed, metaspace = client.memory()
print("\nAnalyzers: ms inside the analyzer, p50 / p90. Heap %d MB used of %d MB committed, resident %d MB." % (used, committed, client.resident()))
