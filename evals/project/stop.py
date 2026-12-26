"""Ends a running matrix: steps.py and its runners, every agent session at work in a stream's checkout with everything it started,
and the Gradle daemons of the streams' Gradle user homes.

usage: stop.py --project <project.json>

Ending steps.py alone leaves its sessions running: an agent session outlives the runner that started it, keeps editing the
checkout and keeps spending. Run this before starting the matrix again, and check with watch.py that no session is left.
"""
import argparse
import os
import re
import signal
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
from run import Project  # noqa: E402


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--project", required=True)
    project = Project(parser.parse_args().project)
    worktrees = [os.path.realpath(os.path.expanduser(stream["worktree"])) for stream in project.streams.values()]
    homes = [project.path(stream["gradle_home"]) for stream in project.streams.values() if "gradle_home" in stream]
    listing = subprocess.run(["ps", "-eo", "pid,ppid,command"], capture_output=True, text=True).stdout.splitlines()[1:]
    rows = [row for row in (line.split(None, 2) for line in listing) if len(row) == 3]
    children, parents = {}, {}
    for pid, ppid, _ in rows:
        children.setdefault(ppid, []).append(pid)
        parents[pid] = ppid

    def tree(pid):
        yield pid
        for child in children.get(pid, []):
            yield from tree(child)

    mine, at = set(), str(os.getpid())
    while at in parents:
        mine.add(at)
        at = parents[at]
    ending = []
    for pid, _, command in rows:
        if re.match(r"\S*[Pp]ython\S* \S*evals/project/(steps|run)\.py\b", command):
            ending += list(tree(pid))
        elif re.search(r"claude -p |codex exec --json", command):
            cwd = subprocess.run(["lsof", "-a", "-p", pid, "-d", "cwd", "-Fn"], capture_output=True, text=True).stdout
            if any(worktree in cwd for worktree in worktrees):
                ending += list(tree(pid))
        elif "GradleDaemon" in command and any(home in command for home in homes):
            ending.append(pid)
    ended = [pid for pid in dict.fromkeys(ending) if pid not in mine]
    for pid in ended:
        try:
            os.kill(int(pid), signal.SIGKILL)
        except ProcessLookupError:
            pass
    print("ended %d processes" % len(ended))


if __name__ == "__main__":
    main()
