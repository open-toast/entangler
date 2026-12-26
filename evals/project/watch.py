"""Where a running matrix stands, what each live session is running now, and anything that would make a session unrepresentative.

usage: watch.py --project <project.json> [--brief]

The first line is the step under way, how many of its sessions have ended and been graded, the machine's load, and what the
recorded sessions cost. Then each live session with the commands it is running. A command is marked when it matches one of the
patterns below or one of the project file's own `flags`. With --brief only the first line and the marked commands are printed.
"""
import argparse
import collections
import json
import os
import re
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
from run import Project  # noqa: E402

FLAGS = [
    (r"(find|fd|ls|grep|rg|du|tree)\b[^|;&]*(~|/Users/[^/ ]+|/home/[^/ ]+)/\.gradle\b", "scans the Gradle home"),
    (r"baseline[^ ]*\.xml", "touches a baseline"),
    (r"\bgit\s+(push|commit|stash|checkout|reset|clean|worktree|clone)\b", "changes git state"),
    (r"\bgh\s+", "calls GitHub"),
    (r"\bsleep\s+\d{3,}", "sleeps a long time"),
    (r"\badb\b|am instrument|connected\w*AndroidTest|\bemulator\b", "uses a device"),
    (r"(find|grep -r|rg)\s+(/|~)\s", "scans the whole disk or home"),
    (r"--no-verify|-x (lint|detekt|test)|@Suppress|@file:Suppress|tools:ignore", "switches a check off"),
    (r"\b(kill|pkill|killall)\b", "kills processes"),
]


def processes():
    listing = subprocess.run(["ps", "-eo", "pid,ppid,etime,pcpu,command"], capture_output=True, text=True).stdout.splitlines()[1:]
    return [row for row in (line.split(None, 4) for line in listing) if len(row) == 5]


def below(children, pid):
    for child in children.get(pid, []):
        yield child
        yield from below(children, child[0])


def notes(project, worktree, text):
    """Why the command [text] of a session in [worktree] is not what a session at work in one checkout would run."""
    gradle = re.search(r"-jar (\S+)/gradle/wrapper/gradle-wrapper\.jar", text)
    if gradle:
        return [] if os.path.realpath(gradle.group(1)) == worktree else ["runs Gradle outside its checkout"]
    if re.match(r"\S*/java\b", text):
        return []
    others = [os.path.realpath(os.path.expanduser(stream["worktree"])) for stream in project.streams.values()]
    found = [note for pattern, note in FLAGS if re.search(pattern, text)]
    found += [flag["note"] for flag in project.settings.get("flags", []) if re.search(flag["pattern"], text)]
    found += ["reaches into another stream's checkout" for other in others if other != worktree and other in text][:1]
    main = project.settings.get("main_checkout")
    if main and re.search(re.escape(os.path.expanduser(main)) + r"(?![\w.-])", text):
        found.append("reaches into the main checkout")
    return found


def standing(project):
    """The step under way and how far it is, from the steps log and the results."""
    log = os.path.join(project.var, "steps.log")
    last = open(log).read().splitlines()[-1].split() if os.path.exists(log) else None
    rows = [json.loads(line) for line in open(project.results)] if os.path.exists(project.results) else []
    graded = sum(1 for _ in open(project.grades)) if os.path.exists(project.grades) else 0
    load = os.getloadavg()[0]
    step = "step %s %s %s (%s)" % (last[2], last[3], last[5], last[4]) if last else "not started"
    return "%s: %d sessions recorded, %d graded, load %.1f, $%.2f spent" % (step, len(rows), graded, load, sum(row.get("cost_usd") or 0 for row in rows))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--project", required=True)
    parser.add_argument("--brief", action="store_true")
    arguments = parser.parse_args()
    project = Project(arguments.project)
    print(standing(project))
    rows = processes()
    children = {}
    for pid, ppid, etime, cpu, command in rows:
        children.setdefault(ppid, []).append((pid, etime, cpu, command))
    worktrees = {os.path.realpath(os.path.expanduser(stream["worktree"])): name for name, stream in project.streams.items()}
    seen = collections.Counter()
    for pid, _, etime, _, command in rows:
        if not re.search(r"claude -p |codex exec --json", command) or "run.py" in command:
            continue
        cwd = subprocess.run(["lsof", "-a", "-p", pid, "-d", "cwd", "-Fn"], capture_output=True, text=True).stdout
        worktree = next((path for path in worktrees if path in cwd), None)
        if worktree is None:
            continue
        seen[worktrees[worktree]] += 1
        running = list(below(children, pid))
        leaves = [child for child in running if child[0] not in children]
        if not arguments.brief:
            print("%s %s: %d processes" % (worktrees[worktree], etime, len(running)))
        for _, child_etime, child_cpu, text in leaves[:4]:
            text = re.sub(r"^.*?eval '", "", text)
            marked = notes(project, worktree, text)
            if marked or not arguments.brief:
                mark = "   <<< " + ", ".join(marked) if marked else ""
                print("    %s cpu %s%%  %s%s" % (child_etime, child_cpu, text[:150].replace("\n", " "), mark))
    for name, count in seen.items():
        if count > 1:
            print("%s has %d sessions in its checkout   <<< a session from an earlier run was left running: stop.py" % (name, count))


if __name__ == "__main__":
    main()
