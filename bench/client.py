"""Client for a running worker's Unix socket. Benchmarks send content with CHECK, so nothing in a worktree is written."""
import json
import os
import re
import socket
import subprocess

HOME = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SOCKET = os.path.join(HOME, "var", "run", "worker.sock")
LAUNCHER = os.path.join(HOME, "bin", "entangle")
# The to-do app's Kotlin files. A run on another project names its own list with --files.
FILES = os.path.join(HOME, "bench", "todo-files.txt")
MODULES = FILES
ANALYZERS = ("spotless", "buf", "detekt", "detekt-tr", "lint")


def ask(request):
    with socket.socket(socket.AF_UNIX) as connection:
        connection.connect(SOCKET)
        connection.sendall(request)
        with connection.makefile("rb") as reply:
            return reply.read().decode()


def check(path, content):
    """Analyzes content as the file at path. Returns the worker's timings."""
    body = content.encode()
    return json.loads(ask(("CHECK %d %s\n" % (len(body), path)).encode() + body))


def analyzers(path, content):
    """The analyzers the build wires for the file at path, in the order tables list them."""
    wired = {analysis["analyzer"] for analysis in check(path, content)["analyses"]}
    return [name for name in ANALYZERS if name in wired]


def start():
    subprocess.run([LAUNCHER, "start"], check=True)


def status():
    return ask(b"CMD status\n")


def listed(listing, worktree):
    """The files a list names, one a line relative to the worktree, as paths."""
    return [os.path.join(worktree, line.strip()) for line in open(listing) if line.strip()]


def worker_pid():
    match = re.match(r"pid (\d+)", status())
    return match.group(1) if match else None


def memory():
    """Heap used, heap committed and metaspace in MB, from the worker's status."""
    match = re.search(r"heap (\d+) MB used of (\d+) MB committed, metaspace (\d+) MB", status())
    return tuple(int(group) for group in match.groups()) if match else (0, 0, 0)


def resident():
    """The worker's resident memory in MB."""
    value = subprocess.run(["ps", "-o", "rss=", "-p", worker_pid()], capture_output=True, text=True).stdout.strip()
    return int(value) // 1024 if value else 0


def gc_millis():
    """Total garbage collection time so far in ms, from the worker's status."""
    return sum(int(value) for value in re.findall(r"collections (\d+) ms", status()))


def percentile(values, fraction):
    ordered = sorted(values)
    return ordered[min(len(ordered) - 1, int(len(ordered) * fraction))] if ordered else 0.0
