"""What each hook step costs as a harness sees it: the wall time of every event in a session that reads and edits one file.

usage: bench/hooks.py <worktree> [--rounds 12] [--think-ms 2000] [--files bench/files.txt]

Each round is a new session on the next file of the list. Events travel as the installed Claude Code hooks send them: the
session start and the prompt through the launcher, which starts a process, and the rest to the worker's HTTP endpoint. Each has
a pause before it as an agent has. Nothing in the worktree is written, so the reply after the edit has nothing new to wait for.
What that reply waits for in a real session is the check of the edited content, which is measured here with the worker's CHECK
request on content it has not seen. The first round is left out.
"""
import argparse
import json
import os
import statistics
import subprocess
import time
import urllib.request
import uuid

import client


def post(url, event):
    request = urllib.request.Request(url, data=json.dumps(event).encode(), headers={"Content-Type": "application/json"})
    started = time.perf_counter()
    with urllib.request.urlopen(request, timeout=120) as response:
        response.read()
    return (time.perf_counter() - started) * 1000


def launch(_, event):
    started = time.perf_counter()
    subprocess.run([client.LAUNCHER, "hook", "claude"], input=json.dumps(event).encode(), stdout=subprocess.DEVNULL, check=True)
    return (time.perf_counter() - started) * 1000


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("worktree")
    parser.add_argument("--rounds", type=int, default=12)
    parser.add_argument("--think-ms", type=int, default=2000)
    parser.add_argument("--files", default=os.path.join(client.HOME, "bench", "files.txt"))
    arguments = parser.parse_args()
    worktree = os.path.abspath(arguments.worktree)
    files = [line.strip() for line in open(arguments.files) if line.strip() and not line.startswith("#")]
    client.start()
    port = open(os.path.join(client.HOME, "var", "port")).read().strip()
    token = open(os.path.join(client.HOME, "var", "run", "token")).read().strip()
    url = "http://127.0.0.1:%s/hook/claude/%s" % (port, token)
    think = arguments.think_ms / 1000
    steps = {}
    inside = {}
    for round_number in range(arguments.rounds + 1):
        path = os.path.join(worktree, files[round_number % len(files)])
        content = open(path).read()
        edited = content + "\n// hooks %d %d\n" % (os.getpid(), round_number)
        session = {"session_id": "bench-" + uuid.uuid4().hex, "cwd": worktree}
        events = [
            ("Session start", launch, {"hook_event_name": "SessionStart"}),
            ("Prompt", launch, {"hook_event_name": "UserPromptSubmit", "prompt": "bench"}),
            ("Read", post, {"hook_event_name": "PostToolUse", "tool_name": "Read", "tool_input": {"file_path": path}}),
            ("Before an edit", post, {"hook_event_name": "PreToolUse", "tool_name": "Write", "tool_input": {"file_path": path, "content": edited}}),
        ]
        measured = []
        for name, send, event in events:
            time.sleep(think)
            measured.append((name, send(url, {**session, **event})))
        measured.append(("After an edit, nothing new to wait for", post(url, {**session, "hook_event_name": "PostToolUse", "tool_name": "Write", "tool_input": {"file_path": path}})))
        time.sleep(think)
        started = time.perf_counter()
        reply = client.check(path, edited + "// checked\n")
        measured.append(("The check an edit's reply waits for", (time.perf_counter() - started) * 1000))
        time.sleep(think)
        measured.append(("Stop", post(url, {**session, "hook_event_name": "Stop"})))
        if round_number == 0:
            continue
        for name, millis in measured:
            steps.setdefault(name, []).append(millis)
        for analysis in reply.get("analyses", []):
            inside.setdefault(analysis["analyzer"], []).append(analysis["runMicros"] / 1000)
    print("| Hook step | Wall p50 ms | p90 |")
    print("|---|---|---|")
    for name, values in steps.items():
        print("| %s | %.1f | %.1f |" % (name, statistics.median(values), client.percentile(values, 0.9)))
    print()
    print("| Analyzer, inside that check | p50 ms | p90 |")
    print("|---|---|---|")
    for analyzer in client.ANALYZERS:
        if analyzer in inside:
            print("| %s | %.1f | %.1f |" % (analyzer, statistics.median(inside[analyzer]), client.percentile(inside[analyzer], 0.9)))


main()
