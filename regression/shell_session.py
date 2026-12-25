"""A session that changes files only through the shell, in a checkout other than the one it was started in.

usage: regression/shell_session.py <worktree>

Sends the worker the hook events an agent runtime would, as a session started in the repository's main checkout whose shell
commands change into <worktree>, and writes the scratch file there as those commands would. Holds when:

- a session that starts in the repository is told which Gradle tasks the analyzers repeat;
- nothing is told about a file with conflict markers in it;
- the problems a shell command wrote are told at a later shell command, an unformatted file with the command that formats it;
- a command that asks Gradle for those tasks is told what their analyzers find in what the branch changes, once;
- once the branch introduces nothing, the agent is told the tasks were not needed;
- the commands the advice names do what it says: check prints what the analyzers find and format rewrites as Spotless would;
- verify finds each bridge saying of the scratch file what the analyzer's stock entry point says;
- no reply refuses or changes a command, and a stop is not blocked once the file is clean.

Runs only against an installation with a registered repository and a worktree that has no changes of its own. No model is called.
"""
import json
import os
import sys
import time

import scratch


def main():
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    worktree = os.path.realpath(sys.argv[1])
    path = os.path.join(worktree, scratch.RELATIVE)
    scratch.require_worker_telling()
    scratch.refuse_changed(worktree)
    started_in = scratch.main_checkout(worktree)
    session = "regression-%d" % int(time.time() * 1000)
    checks = scratch.Checks()
    intervened = []

    def hook(name, command=None):
        event = {"session_id": session, "cwd": started_in, "hook_event_name": name}
        if command is not None:
            event.update({"tool_name": "Bash", "tool_input": {"command": command}})
        reply = json.loads(scratch.ask("HOOK claude\n" + json.dumps(event)) or "{}")
        specific = reply.get("hookSpecificOutput", {})
        intervened.extend(key for key in ("permissionDecision", "updatedInput") if key in specific)
        if reply.get("decision") == "block":
            return "blocked", reply.get("reason", "")
        return "told" if specific.get("additionalContext") else "nothing", specific.get("additionalContext", "")

    def shell(content):
        """What a shell command that rewrites the scratch file looks like to the worker, before and after it runs."""
        command = "cd %s && python3 - <<'PY'\nopen('%s', 'w').write(...)\nPY" % (worktree, scratch.RELATIVE)
        hook("PreToolUse", command)
        with open(path, "w") as file:
            file.write(content)
        hook("PostToolUse", command)

    def compared(lines):
        return all("verified" in lines.get(analyzer, "") for analyzer in scratch.COMPARED)

    neighbor = next(os.path.join(os.path.dirname(path), name) for name in sorted(os.listdir(os.path.dirname(path))) if name.endswith(".kt"))
    look = "cd %s && git status --short" % worktree
    tasks = " ".join("%s:%s" % (scratch.MODULE, task) for task in scratch.CHECK_TASKS)
    gradle = "cd %s && ./gradlew %s %s:testDebugUnitTest 2>&1 | tail -5" % (worktree, tasks, scratch.MODULE)
    apply = "cd %s && ./gradlew %s:%s" % (worktree, scratch.MODULE, scratch.FORMAT_TASK)
    try:
        kind, standing = hook("SessionStart")
        checks.expect(kind == "told" and all(task in standing for task in scratch.CHECK_TASKS + (scratch.FORMAT_TASK,)), "a session that starts in the repository is told which Gradle tasks the analyzers repeat", standing)
        checks.expect(scratch.named(standing) == ["check", "format"], "and which commands check and format a file, both of which are tried below", standing)
        hook("UserPromptSubmit")

        shell(scratch.CONFLICTED)
        told = ""
        for _ in range(4):
            scratch.wait(1)
            told += hook("PreToolUse", look)[1]
            told += hook("PostToolUse", look)[1]
        analyzed = [analysis for event in scratch.events_of(session) for analysis in event.get("analyses", []) if analysis.get("analyzer") == "spotless"]
        checks.expect(told == "" and any(analysis.get("outcome") == "FAILED" for analysis in analyzed), "nothing is told about a file with conflict markers in it", (told, analyzed))

        shell(scratch.PROBLEMS)
        told = ""
        deadline = time.time() + 60
        while time.time() < deadline and not (scratch.DETEKT_RULE in told and scratch.LINT_RULE in told):
            scratch.wait(1)
            told += hook("PreToolUse", look)[1]
            told += hook("PostToolUse", look)[1]
        checks.expect(scratch.RELATIVE in told, "a later shell command is told about the file a shell command wrote", told)
        checks.expect(scratch.DETEKT_RULE in told and scratch.LINT_RULE in told, "with what detekt and lint say of it", told)
        lines, rules = scratch.printed(scratch.launcher("check", path))
        both = scratch.DETEKT_RULE in rules.get("detekt", []) and scratch.LINT_RULE in rules.get("lint", [])
        checks.expect(both, "the check command prints the same of it", lines)
        output = scratch.launcher("check", path, neighbor)
        checks.expect(all(name in output.splitlines() for name in (scratch.RELATIVE, os.path.relpath(neighbor, worktree))), "and takes more than one file", output)
        lines, rules = scratch.printed(scratch.launcher("verify", path))
        both = scratch.DETEKT_RULE in rules.get("detekt", []) and scratch.LINT_RULE in rules.get("lint", [])
        checks.expect(both and compared(lines), "the verify command finds the bridges saying of it what the stock entry points say", lines)

        kind, answer = hook("PreToolUse", gradle)
        checks.expect(kind == "told" and all(task in answer for task in scratch.CHECK_TASKS), "a command that asks Gradle for %s is told what their analyzers find" % ", ".join(scratch.CHECK_TASKS), (kind, answer))
        checks.expect(scratch.DETEKT_RULE in answer and scratch.LINT_RULE not in answer, "which is detekt's findings and not those of lint, which was not asked for", answer)
        checks.expect(hook("PreToolUse", gradle)[0] == "nothing", "the same command again is told nothing, the findings having been told")

        shell(scratch.CLEAN)
        kind, answer = hook("PreToolUse", gradle)
        checks.expect(kind == "told" and "found no problems" in answer and "the 1 source file this branch changes" in answer, "once the file is clean the agent is told the tasks were not needed", (kind, answer))
        checks.expect(scratch.named(answer) == ["check"], "and how to check a file", answer)
        lines, rules = scratch.printed(scratch.launcher("check", path))
        checks.expect(lines and all(" OK " in line for line in lines.values()) and not any(rules.values()), "the check command prints no problem in it", lines)
        lines, rules = scratch.printed(scratch.launcher("verify", path))
        checks.expect(compared(lines) and not any(rules.values()), "and the verify command finds the bridges and the stock entry points agreeing on that", lines)

        shell(scratch.UNFORMATTED)
        told = ""
        deadline = time.time() + 30
        while time.time() < deadline and " spotless format: " not in told:
            scratch.wait(1)
            told += hook("PreToolUse", look)[1]
            told += hook("PostToolUse", look)[1]
        checks.expect("To format: %s format %s" % (scratch.LAUNCHER, path) in told, "a later shell command is told that Spotless would rewrite an unformatted file, with the command that formats it", told)
        kind, answer = hook("PreToolUse", apply)
        checks.expect(kind == "told" and " spotless format: " in answer and "found no problems" not in answer, "%s on an unformatted file is told that Spotless would rewrite it" % scratch.FORMAT_TASK, (kind, answer))
        checks.expect("%s format %s" % (scratch.LAUNCHER, path) in answer, "and the command that formats the file", answer)
        output = scratch.launcher("format", path)
        checks.expect("formatted" in output and open(path).read() == scratch.CLEAN, "which rewrites the file as Spotless would", output)
        hook("PostToolUse", apply)
        kind, answer = hook("PreToolUse", apply)
        checks.expect(kind == "told" and "found no problems" in answer, "after which the agent is told %s was not needed" % scratch.FORMAT_TASK, (kind, answer))

        kind, reason = hook("Stop")
        checks.expect(kind != "blocked", "a stop is not blocked once the file is clean", reason)
        checks.expect(not intervened, "no reply refused or changed a command", intervened)
        verdicts = sorted(event["tasks"]["verdict"] for event in scratch.events_of(session) if event.get("tasks"))
        checks.expect(verdicts == ["nothing found"] * 2 + ["problems found"] * 3, "the event log records what the analyzers found at each of the five requests", verdicts)
    finally:
        if os.path.exists(path):
            os.remove(path)
    checks.finish()


main()
