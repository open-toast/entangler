"""A real agent that changes a file through the shell and has to leave it passing static analysis.

usage: regression/agent_session.py <worktree> [--harness claude|codex] [--command <executable>] [--model <name>] [--transcript <file>]

Starts a headless Claude Code or Codex session in <worktree> with the installed hooks, and asks it to write the scratch file with
a shell command and to leave it passing the repository's static analysis. Holds when the worker heard of the agent's shell
commands, every analyzer checked the file the agent leaves and found no problems in it, and the agent never asked Gradle for the
tasks the analyzers repeat, which is what the worker's advice is for.

The agent decides what it does, so this can fail without a regression: read what it did, which --transcript saves as the harness
printed it, before concluding. Runs only where the harness is installed and signed in, costs a few cents, and needs a worktree
with no changes of its own. For Codex the hooks must already be trusted in the Codex home the command runs with. A machine with
more than one install of a harness names the one to run with --command, as in --harness codex --command codex-alt.
"""
import argparse
import json
import os
import subprocess

import scratch

PROMPT = (
    "Use only shell commands, and no subagents. Step 1: with one shell command (a heredoc), create the file %s containing package %s "
    "and a public class %s with one function: fun now(): Long = System.currentTimeMillis(). Step 2: leave the file passing this "
    "repository's static analysis (Spotless, detekt and Android lint). Change the class in whatever way that takes, with shell "
    "commands. Do not commit and do not switch to another worktree: this one is yours for this task."
)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("worktree")
    parser.add_argument("--harness", choices=("claude", "codex"), default="claude")
    parser.add_argument("--command")
    parser.add_argument("--model")
    parser.add_argument("--transcript")
    arguments = parser.parse_args()
    worktree = os.path.realpath(arguments.worktree)
    path = os.path.join(worktree, scratch.RELATIVE)
    scratch.require_worker_telling()
    scratch.refuse_changed(worktree)
    prompt = PROMPT % (scratch.RELATIVE, scratch.PACKAGE, scratch.NAME)
    if arguments.harness == "claude":
        command = [arguments.command or "claude", "-p", prompt, "--strict-mcp-config", "--model", arguments.model or "haiku", "--allowedTools", "Bash"]
        command += ["--output-format", "stream-json", "--verbose", "--no-session-persistence", "--max-budget-usd", "1.00"]
    else:
        command = [arguments.command or "codex", "exec", "--json", "--ephemeral", "-s", "workspace-write"] + (["-m", arguments.model] if arguments.model else []) + [prompt]
    checks = scratch.Checks()
    try:
        run = subprocess.run(command, cwd=worktree, stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=1200)
        if arguments.transcript:
            with open(arguments.transcript, "w") as transcript:
                transcript.write(run.stdout)
        session = None
        for line in run.stdout.splitlines():
            try:
                event = json.loads(line)
            except ValueError:
                continue
            session = session or event.get("session_id") or event.get("thread_id")
        checks.expect(run.returncode == 0 and session is not None, "the %s session ran" % arguments.harness, run.stderr[-600:])
        events = scratch.events_of(session) if session else []
        asked = ["%s: %s" % (event["tasks"]["asked"], event["tasks"]["verdict"]) for event in events if event.get("tasks")]
        heard = sorted({event.get("event") for event in events if event.get("tool")})
        checks.expect("PostToolUse" in heard, "the worker heard of its shell commands", "tool events recorded for session %s: %s" % (session, heard))
        told = [finding for event in events for finding in event.get("told", [])]
        print("      findings told: %d; stops blocked: %d" % (len(told), sum(1 for event in events if event.get("blocked"))))
        checks.expect(not asked, "the agent did not ask Gradle for the tasks the analyzers repeat", asked)
        report = scratch.launcher("check", path) if os.path.exists(path) else "the agent left no file"
        lines, rules = scratch.printed(report)
        checked = all(" OK " in lines.get(analyzer, "") for analyzer in scratch.ANALYZERS)
        checks.expect(checked and not any(rules.values()), "every analyzer checked the file the agent left and found no problems", report)
    finally:
        if os.path.exists(path):
            os.remove(path)
    checks.finish()


main()
