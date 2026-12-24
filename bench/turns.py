"""What the end of a turn costs: the stop hook's wall time for a session that has edited a file.

Usage: turns.py <worktree> [--rounds N] [--file <path relative to the worktree>]

Each round is a new session. It reports an edit to the file without changing it, then stops, so the stop looks for files changed
through the shell, re-analyzes the file and asks for the repo checks. Nothing in the worktree is written, so from the second
round on the repo checks answer from their last run.
"""
import argparse
import json
import os
import time
import uuid

import client


def hook(event):
    started = time.perf_counter()
    client.ask(b"HOOK claude\n" + json.dumps(event).encode() + b"\n")
    return (time.perf_counter() - started) * 1000


def spread(values):
    return "%.0f / %.0f / %.0f" % (client.percentile(values, 0.5), client.percentile(values, 0.9), max(values))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("worktree")
    parser.add_argument("--rounds", type=int, default=10)
    parser.add_argument("--file")
    arguments = parser.parse_args()
    worktree = os.path.abspath(arguments.worktree)
    relative = arguments.file or open(os.path.join(client.HOME, "bench", "files.txt")).readline().strip()
    client.start()
    edits, stops = [], []
    for _ in range(arguments.rounds + 1):
        session = {"session_id": "bench-" + uuid.uuid4().hex, "cwd": worktree}
        edit = {"hook_event_name": "PostToolUse", "tool_name": "Edit", "tool_input": {"file_path": os.path.join(worktree, relative)}}
        edits.append(hook({**session, **edit}))
        time.sleep(2)
        stops.append(hook({**session, "hook_event_name": "Stop"}))
    print("| Hook | Wall p50 / p90 / max ms |")
    print("|---|---|")
    print("| An edit, as a session's first event | %s |" % spread(edits[1:]))
    print("| Stop, nothing changed since the last repo-check run | %s |" % spread(stops[1:]))
    print()
    print("The first round is left out: it runs the repo checks. Its stop took %.0f ms." % stops[0])


if __name__ == "__main__":
    main()
