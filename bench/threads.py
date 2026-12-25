"""Where the running worker's processor time goes, by kind of thread, from a macOS `sample` of its native stacks.

usage: bench/threads.py [--seconds 5] [--keep <file>]
Run it during a steady stage of a load benchmark. Sampling slows the worker while it runs, so read the shares, not the rates.
Prints cores in use per kind of thread, then where the virtual threads' carriers were: compiled Java code, the JVM itself, or a
system call, with the native callers of the most common system calls. Analyses and hook handlers all run on virtual threads.
"""
import argparse
import collections
import os
import re
import subprocess
import tempfile

import client

WAITING = (
    "__psynch_cvwait",
    "semaphore_wait_trap",
    "mach_msg2_trap",
    "mach_msg_overwrite",
    "__ulock_wait",
    "kevent",
    "__workq_kernreturn",
    "__accept",
    "__psynch_mutexwait",
    "__semwait_signal",
    "__select",
    "__sigwait",
    "poll",
)
KINDS = [
    ("virtual threads", r"ForkJoinPool-\d+-worker"),
    ("GC pauses", r"GC Thread"),
    ("GC concurrent marking", r"G1 (Main Marker|Conc)"),
    ("GC refinement and service", r"G1 (Refine|Service)"),
    ("JIT compiler", r"Compiler"),
    ("common fork-join pool", r"ForkJoinPool"),
    ("transport", r"(front|unix-|HTTP-|http|accept|Dispatcher)"),
]

parser = argparse.ArgumentParser()
parser.add_argument("--seconds", type=int, default=5)
parser.add_argument("--keep")
arguments = parser.parse_args()

target = arguments.keep or os.path.join(tempfile.mkdtemp(), "sample.txt")
subprocess.run(["sample", client.worker_pid(), str(arguments.seconds), "1", "-file", target], capture_output=True)
lines = open(target, errors="replace").read().split("\n")
begin = next(index for index, line in enumerate(lines) if line.startswith("Call graph:"))
end = next(index for index, line in enumerate(lines) if line.startswith("Total number in stack"))

threads = []
for line in lines[begin + 1:end]:
    header = re.match(r"^\s+(\d+) Thread_\w+(?::?\s*(.*))?$", line)
    if header:
        threads.append({"name": (header.group(2) or "").strip(), "total": int(header.group(1)), "rows": []})
        continue
    frame = re.match(r"^([\s+!:|]+)(\d+) (.+?)(?:  \(in ([^)]+)\))?(?: \+ .*| \[0x.*)?$", line)
    if frame and threads:
        threads[-1]["rows"].append((len(frame.group(1)), int(frame.group(2)), frame.group(3).strip(), frame.group(4) or ""))


def kind(name):
    return next((label for label, pattern in KINDS if re.search(pattern, name)), "other")


running = collections.Counter()
where = collections.Counter()
callers = collections.defaultdict(collections.Counter)
for thread in threads:
    rows = thread["rows"]
    label = kind(thread["name"])
    path = []
    for index, (depth, count, symbol, library) in enumerate(rows):
        while path and path[-1][0] >= depth:
            path.pop()
        path.append((depth, symbol))
        below = 0
        child_depth = None
        for later in rows[index + 1:]:
            if later[0] <= depth:
                break
            if child_depth is None:
                child_depth = later[0]
            if later[0] == child_depth:
                below += later[1]
        own = count - below
        if own <= 0 or symbol.startswith(WAITING):
            continue
        running[label] += own
        if label != "virtual threads":
            continue
        if library == "libsystem_kernel.dylib":
            where["system call " + symbol] += own
            callers[symbol][" > ".join(name for _, name in path[:-1] if not name.startswith("???"))[-110:]] += own
        elif symbol.startswith("???"):
            where["compiled Java code"] += own
        else:
            where[library or "unknown"] += own

each = max(thread["total"] for thread in threads)
print("| Threads | Cores in use |")
print("|---|---|")
for label, count in running.most_common():
    print("| %s | %.2f |" % (label, count / each))
print("| all | %.2f |" % (sum(running.values()) / each))
print("\n| Virtual threads were in | Share |")
print("|---|---|")
for label, count in where.most_common(12):
    print("| %s | %.1f%% |" % (label, 100.0 * count / running["virtual threads"]))
print()
for symbol, paths in sorted(callers.items(), key=lambda item: -sum(item[1].values()))[:5]:
    for path, count in paths.most_common(2):
        print("%s, %.1f%%: %s" % (symbol, 100.0 * count / running["virtual threads"], path))
