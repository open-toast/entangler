"""What each hook costs as a harness sees it: the wall time of every event in a session that reads and edits one file.

usage: bench/hooks.py <worktree> [--harness claude|codex] [--rounds 12] [--skip N] [--think-ms 2000] [--files bench/todo-files.txt]

Each round is a new session on the next file of the list. Events travel as the installed hooks of the harness send them. For
Claude Code that is the launcher for the session start and the prompt, which starts a process in a shell, and the worker's HTTP
endpoint for the rest. For Codex it is the launcher in a login shell for the session start and one MCP connection for the rest.
Each event has a pause before it, as an agent has, except the one after an edit, which follows the edit at once.

The edit is real: the file gets a trailing comment and is put back when the round ends, so use a worktree with no changes of
its own. The sessions before the measured ones are left out: one for each file unless --skip says otherwise, so that the worker
has seen every module before a measured session comes to it. The first time, it reads the module's classpath and builds its
compiler sessions, which --skip 1 on a worker that was just started measures.

A Claude Code session ends twice: once after a shell command, when the worker has already looked through the checkout, and once
after a tool call that could have changed a file unseen, when it looks again. Codex sends no event after such a call, so the
worker looks at every end of a Codex session's turn.

The second table is the same events, with the same pauses, in a directory that is no checkout, so the worker has nothing to do:
what the transport alone costs.
"""
import argparse
import json
import os
import statistics
import subprocess
import sys
import time
import urllib.request
import uuid

import client

MCP_LAUNCHER = os.path.join(client.HOME, "bin", "entangle-mcp")
GRADLE = "./gradlew spotlessCheck detekt"
LOOK = "git status --short"
SEARCH = {"tool_name": "Grep", "tool_input": {"pattern": "bench"}}


class Claude:
    """Sends events as Claude Code's hooks do."""

    name = "claude"
    reads = True
    every_call = True

    def __init__(self):
        self.url = "http://127.0.0.1:%s/hook/claude" % open(os.path.join(client.HOME, "var", "port")).read().strip()

    def opening(self, event):
        started = time.perf_counter()
        subprocess.run(["/bin/sh", "-c", client.LAUNCHER + " hook claude"], input=json.dumps(event).encode(), stdout=subprocess.DEVNULL, check=True)
        return (time.perf_counter() - started) * 1000

    prompt = opening

    def tool(self, event):
        request = urllib.request.Request(self.url, data=json.dumps(event).encode(), headers={"Content-Type": "application/json"})
        started = time.perf_counter()
        with urllib.request.urlopen(request, timeout=120) as response:
            response.read()
        return (time.perf_counter() - started) * 1000

    def edit(self, path, content):
        return {"tool_name": "Write", "tool_input": {"file_path": path, "content": content}}

    def close(self):
        pass


class Codex:
    """Sends events as Codex's hooks do: every one but the session start is a call of the worker's MCP tool."""

    name = "codex"
    reads = False
    every_call = False

    def __init__(self):
        self.server = subprocess.Popen([MCP_LAUNCHER], stdin=subprocess.PIPE, stdout=subprocess.PIPE)
        self.calls = 0
        self.call("initialize", {"protocolVersion": "2025-03-26", "capabilities": {}, "clientInfo": {"name": "bench", "version": "0"}})

    def call(self, method, params):
        self.calls += 1
        self.server.stdin.write((json.dumps({"jsonrpc": "2.0", "id": self.calls, "method": method, "params": params}) + "\n").encode())
        self.server.stdin.flush()
        return json.loads(self.server.stdout.readline())

    def opening(self, event):
        started = time.perf_counter()
        command = [os.environ.get("SHELL", "/bin/zsh"), "-lc", client.LAUNCHER + " hook codex"]
        subprocess.run(command, input=json.dumps(event).encode(), stdout=subprocess.DEVNULL, check=True)
        return (time.perf_counter() - started) * 1000

    def tool(self, event):
        event = dict(event)
        event["event"] = event.pop("hook_event_name")
        started = time.perf_counter()
        self.call("tools/call", {"name": "static_analysis", "arguments": event})
        return (time.perf_counter() - started) * 1000

    prompt = tool

    def edit(self, path, content):
        return {"tool_name": "apply_patch", "tool_input": {"command": "*** Begin Patch\n*** Update File: %s\n@@\n+// bench\n*** End Patch" % path}}

    def close(self):
        self.server.stdin.close()
        self.server.wait()


def session(harness, cwd, path, think, quiet):
    """One session's events and what each cost, in order. A quiet session gives the worker nothing to do."""
    common = {"session_id": "bench-" + uuid.uuid4().hex, "cwd": cwd}
    original = None if quiet else open(path).read()
    edited = None if quiet else original + "\n// hooks %d %s\n" % (os.getpid(), common["session_id"][-8:])
    shell = lambda name, command: {"hook_event_name": name, "tool_name": "Bash", "tool_input": {"command": command}}
    change = harness.edit(path, edited)
    steps = [
        ("Session start", harness.opening, {"hook_event_name": "SessionStart"}, True),
        ("Prompt", harness.prompt, {"hook_event_name": "UserPromptSubmit", "prompt": "bench"}, True),
    ]
    if harness.reads:
        steps.append(("Read", harness.tool, {"hook_event_name": "PostToolUse", "tool_name": "Read", "tool_input": {"file_path": path}}, True))
    steps += [
        ("Before an edit", harness.tool, {"hook_event_name": "PreToolUse", **change}, True),
        ("After an edit", harness.tool, {"hook_event_name": "PostToolUse", **change}, False),
        ("Before a shell command", harness.tool, shell("PreToolUse", LOOK), True),
        ("After a shell command", harness.tool, shell("PostToolUse", LOOK), True),
        ("Before a shell command that runs Gradle's analyzer tasks", harness.tool, shell("PreToolUse", GRADLE), True),
        ("Stop", harness.tool, {"hook_event_name": "Stop"}, True),
    ]
    if harness.every_call:
        steps += [
            ("After a tool call the worker cannot follow", harness.tool, {"hook_event_name": "PostToolUse", **SEARCH}, True),
            ("Stop after such a call", harness.tool, {"hook_event_name": "Stop"}, True),
        ]
    measured = []
    try:
        for name, send, event, pause in steps:
            if pause:
                time.sleep(think)
            elif not quiet:
                with open(path, "w") as file:
                    file.write(edited)
            measured.append((name, send({**common, **event})))
    finally:
        if not quiet:
            with open(path, "w") as file:
                file.write(original)
    return common["session_id"], measured


def inside(sessions):
    """How long the worker spent on each event of the sessions, by event and tool, in the order the events were sent."""
    spent = {}
    with open(os.path.join(client.HOME, "var", "log", "events.jsonl")) as log:
        for line in log:
            if '"session":"bench-' not in line:
                continue
            row = json.loads(line)
            if row["session"] in sessions:
                spent.setdefault(row["session"], []).append(row["micros"] / 1000)
    return spent


def table(title, harness, rows, worker):
    print("| %s, %s | Response time (p50 / p90) | Inside the worker (p50) |" % (title, harness.name))
    print("|---|---|---|")
    for name, values in rows.items():
        print("| %s | %.1f / %.1f ms | %.1f ms |" % (name, statistics.median(values), client.percentile(values, 0.9), statistics.median(worker[name])))
    print()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("worktree")
    parser.add_argument("--harness", choices=("claude", "codex"), default="claude")
    parser.add_argument("--rounds", type=int, default=12)
    parser.add_argument("--skip", type=int)
    parser.add_argument("--think-ms", type=int, default=2000)
    parser.add_argument("--files", default=client.FILES)
    arguments = parser.parse_args()
    worktree = os.path.realpath(arguments.worktree)
    files = client.listed(arguments.files, worktree)
    client.start()
    if "mode ON" not in client.status():
        sys.exit("the worker's mode is off, so it would answer nothing: run `bin/entangle mode on` first")
    harness = Claude() if arguments.harness == "claude" else Codex()
    try:
        for title, quiet, cwd in (("Hook", False, worktree), ("Hook with nothing to do", True, "/")):
            skipped = 1 if quiet else len(files) if arguments.skip is None else arguments.skip
            runs = []
            for number in range(skipped + arguments.rounds):
                path = "/nowhere/A.kt" if quiet else files[number % len(files)]
                runs.append(session(harness, cwd, path, arguments.think_ms / 1000, quiet))
            time.sleep(1)
            spent = inside({name for name, _ in runs[skipped:]})
            rows, worker = {}, {}
            for name, measured in runs[skipped:]:
                for index, (step, millis) in enumerate(measured):
                    rows.setdefault(step, []).append(millis)
                    worker.setdefault(step, []).append(spent.get(name, [0] * len(measured))[index] if index < len(spent.get(name, [])) else 0)
            table(title, harness, rows, worker)
    finally:
        harness.close()


main()
