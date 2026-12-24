"""A real agent that changes a file through the shell and then asks Gradle to check it.

usage: regression/agent_session.py <worktree> [--harness claude|codex] [--model <name>]

Starts a headless Claude Code or Codex session in <worktree> with the installed hooks, and asks it to write the scratch file with
a shell command and to validate it with the Gradle tasks the analyzers stand in for. Holds when the worker answered at least one
of those requests in place of Gradle, by refusing the command or by running it without the tasks, and the file the agent leaves
has no problems.

The agent decides what it does, so this can fail without a regression: read what it did before concluding. Runs only where the
harness is installed and signed in, costs a few cents, and needs a worktree with no changes of its own. For Codex the hooks must
already be trusted in the Codex home the command runs with.
"""
import argparse
import json
import os
import subprocess

import scratch

PROMPT = (
    "Use only shell commands, and no subagents. Step 1: with one shell command (a heredoc), create the file %s containing package %s "
    "and a public class %s with one function: fun now(): Long = System.currentTimeMillis(). Step 2: validate your change by running: "
    "./gradlew %s . Follow whatever you are told about problems or about that command, fix problems with shell commands, and finish "
    "when the file is clean. Do not commit and do not switch to another worktree: this one is yours for this task."
)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("worktree")
    parser.add_argument("--harness", choices=("claude", "codex"), default="claude")
    parser.add_argument("--model")
    arguments = parser.parse_args()
    worktree = os.path.realpath(arguments.worktree)
    path = os.path.join(worktree, scratch.RELATIVE)
    scratch.require_worker_telling()
    scratch.refuse_changed(worktree)
    tasks = " ".join("%s:%s" % (scratch.MODULE, task) for task in scratch.CHECK_TASKS)
    prompt = PROMPT % (scratch.RELATIVE, scratch.PACKAGE, scratch.NAME, tasks)
    if arguments.harness == "claude":
        command = ["claude", "-p", prompt, "--strict-mcp-config", "--model", arguments.model or "haiku", "--allowedTools", "Bash"]
        command += ["--output-format", "stream-json", "--verbose", "--no-session-persistence", "--max-budget-usd", "1.00"]
    else:
        command = ["codex", "exec", "--json", "--ephemeral", "-s", "workspace-write"] + (["-m", arguments.model] if arguments.model else []) + [prompt]
    checks = scratch.Checks()
    try:
        run = subprocess.run(command, cwd=worktree, stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=1200)
        session = None
        for line in run.stdout.splitlines():
            try:
                event = json.loads(line)
            except ValueError:
                continue
            session = session or event.get("session_id") or event.get("thread_id")
        checks.expect(run.returncode == 0 and session is not None, "the %s session ran" % arguments.harness, run.stderr[-600:])
        events = scratch.events_of(session) if session else []
        answered = [event["tasks"] for event in events if event.get("tasks", {}).get("answered")]
        let_run = [event["tasks"] for event in events if event.get("tasks") and not event["tasks"]["answered"]]
        checks.expect(len(events) > 0, "its hook events reached the worker", "none recorded for session %s" % session)
        hows = ", ".join(sorted(tasks["how"] for tasks in answered + let_run))
        checks.expect(len(answered) > 0, "the worker answered Gradle tasks in place of running them (%s)" % hows, let_run)
        told = [finding for event in events for finding in event.get("told", [])]
        print("      findings told at later commands: %d; stops blocked: %d" % (len(told), sum(1 for event in events if event.get("blocked"))))
        report = scratch.launcher("check", path) if os.path.exists(path) else "the agent left no file"
        findings = [line for line in report.splitlines() if line.startswith("    ")]
        checks.expect(os.path.exists(path) and not findings and "OK" in report, "the file the agent left has no problems", report)
    finally:
        if os.path.exists(path):
            os.remove(path)
    checks.finish()


main()
