"""Runs the whole matrix a step at a time: one task in one arm on every stream at once, then the grading of that step.

usage: steps.py --project <project.json> [--first 1] [--last N]

The order is breadth first: a task without entangler, the same task with it, then the next task, and all of that once per
repeat. A step's sessions run side by side, one per stream. Grading starts only when every session of the step has ended, and
the next step only when every grading has, so a session never shares the machine with a grading run and each step is measured
under the load of its own sessions.

Before the first step every stream's checkout is put back at the project's commit, and Gradle daemons that belong to the
streams' Gradle user homes are stopped. The steps and their times go to `steps.log` in the project's var directory, and the
machine's load to `load.log`.
"""
import argparse
import os
import subprocess
import sys
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
from run import Project, reset  # noqa: E402


def steps(project):
    number = 0
    for repeat in range(project.settings.get("repeats", 1)):
        for task in project.tasks:
            for arm in ("off", "on"):
                number += 1
                yield number, repeat + 1, task["id"], arm


def stop_daemons(project):
    """Ends the Gradle daemons started from the streams' own Gradle user homes, which a step would otherwise find busy or stale."""
    homes = [project.path(stream["gradle_home"]) for stream in project.streams.values() if "gradle_home" in stream]
    listing = subprocess.run(["ps", "-eo", "pid,command"], capture_output=True, text=True).stdout.splitlines()
    for line in listing:
        pid, _, command = line.strip().partition(" ")
        if "GradleDaemon" in command and any(home in command for home in homes):
            subprocess.run(["kill", pid])


def sample(project):
    """Records the machine's load every half minute, for the report's mean load per step."""
    while True:
        with open(os.path.join(project.var, "load.log"), "a") as log:
            log.write("%d %.2f\n" % (time.time(), os.getloadavg()[0]))
        time.sleep(30)


def together(project, file, words):
    """Runs run.py with [words] once per stream, side by side, and waits for all of them."""
    running = []
    for name in project.streams:
        output = open(os.path.join(project.var, "stream-%s.log" % name), "a")
        command = [sys.executable, os.path.join(HERE, "run.py"), "--project", file, "--stream", name, *words]
        running.append((name, subprocess.Popen(command, stdout=output, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL)))
    return {name: process.wait() for name, process in running}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--project", required=True)
    parser.add_argument("--first", type=int, default=1)
    parser.add_argument("--last", type=int, default=10 ** 6)
    arguments = parser.parse_args()
    project = Project(arguments.project)
    os.makedirs(project.var, exist_ok=True)
    for stream in project.streams.values():
        reset(os.path.realpath(os.path.expanduser(stream["worktree"])), project.base)
    stop_daemons(project)
    time.sleep(3)
    file = os.path.abspath(arguments.project)
    sampler = threading.Thread(target=sample, args=(project,), daemon=True)
    sampler.start()

    def note(*words):
        with open(os.path.join(project.var, "steps.log"), "a") as file:
            file.write(" ".join(str(word) for word in (int(time.time()), *words)) + "\n")

    for number, repeat, task, arm in steps(project):
        if number < arguments.first:
            continue
        if number > arguments.last:
            break
        note("step", number, arm, "start", task, repeat)
        exits = together(project, file, ["--tasks", task, "--arms", arm, "--defer-grading"])
        note("step", number, arm, "sessions-ended", task, repeat)
        if any(exits.values()):
            sys.exit("step %d stopped: %s" % (number, {name: code for name, code in exits.items() if code}))
        together(project, file, ["--grade-pending"])
        note("step", number, arm, "graded", task, repeat)


if __name__ == "__main__":
    main()
