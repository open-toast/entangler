"""Client for a running worker's Unix socket. Benchmarks send content with CHECK, so nothing in a worktree is written."""
import json
import os
import re
import socket
import subprocess

HOME = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SOCKET = os.path.join(HOME, "var", "run", "worker.sock")
LAUNCHER = os.path.join(HOME, "bin", "entangler")
ANALYZERS = ("ktlint", "detekt", "detekt-tr", "lint")


def ask(request):
    connection = socket.socket(socket.AF_UNIX)
    connection.connect(SOCKET)
    connection.sendall(request)
    reply = b""
    while True:
        chunk = connection.recv(65536)
        if not chunk:
            break
        reply += chunk
    connection.close()
    return reply.decode()


def command(*words):
    return ask(("CMD " + " ".join(words) + "\n").encode())


def check(path, content, compiled=False):
    """Analyzes content as the file at path, as a hook would. Returns the worker's timings.

    With compiled, type resolution always says whether the content compiles, which it otherwise does only when it reports a finding."""
    body = content.encode()
    return json.loads(ask(("CHECK %s%d %s\n" % ("compiled " if compiled else "", len(body), path)).encode() + body))


def start():
    subprocess.run([LAUNCHER, "start"], check=True)


def status():
    return command("status")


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
