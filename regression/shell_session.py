"""A session that changes files only through the shell, in a checkout other than the one it was started in.

usage: regression/shell_session.py <worktree>

Sends the worker the hook events an agent runtime would, as a session started in the repository's main checkout whose shell
commands change into <worktree>, and writes the scratch file there as those commands would. Holds when:

- the problems a shell command wrote are told at a later shell command;
- a command that asks Gradle for tasks the analyzers stand in for is refused with the problems the branch introduces;
- the same command repeated unchanged gets the same answer, and one that carries ENTANGLER_RUN=1 is let run;
- once the branch introduces nothing, the command runs without those tasks and only the agent is told;
- the formatting task is swapped for the formatter, which rewrites the file as Spotless would;
- a stop is not blocked once the file is clean.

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

    def hook(name, command=None):
        event = {"session_id": session, "cwd": started_in, "hook_event_name": name}
        if command is not None:
            event.update({"tool_name": "Bash", "tool_input": {"command": command}})
        reply = json.loads(scratch.ask("HOOK claude\n" + json.dumps(event)) or "{}")
        specific = reply.get("hookSpecificOutput", {})
        if specific.get("permissionDecision") == "deny":
            return "refused", specific.get("permissionDecisionReason", "")
        if reply.get("decision") == "block":
            return "blocked", reply.get("reason", "")
        if "updatedInput" in specific:
            return "rewritten", "%s\n%s" % (specific["updatedInput"].get("command", ""), specific.get("additionalContext", ""))
        return "told" if specific.get("additionalContext") else "nothing", specific.get("additionalContext", "")

    def shell(content):
        """What a shell command that rewrites the scratch file looks like to the worker, before and after it runs."""
        command = "cd %s && python3 - <<'PY'\nopen('%s', 'w').write(...)\nPY" % (worktree, scratch.RELATIVE)
        hook("PreToolUse", command)
        with open(path, "w") as file:
            file.write(content)
        hook("PostToolUse", command)

    look = "cd %s && git status --short" % worktree
    tasks = " ".join("%s:%s" % (scratch.MODULE, task) for task in scratch.CHECK_TASKS)
    gradle = "cd %s && ./gradlew %s %s:testDebugUnitTest 2>&1 | tail -5" % (worktree, tasks, scratch.MODULE)
    apply = "cd %s && ./gradlew %s:%s" % (worktree, scratch.MODULE, scratch.FORMAT_TASK)
    try:
        hook("SessionStart")
        hook("UserPromptSubmit")

        shell(scratch.PROBLEMS)
        told = ""
        deadline = time.time() + 60
        while time.time() < deadline and not (scratch.DETEKT_RULE in told and scratch.LINT_RULE in told):
            scratch.wait(1)
            told += hook("PreToolUse", look)[1]
            told += hook("PostToolUse", look)[1]
        checks.expect(scratch.RELATIVE in told, "a later shell command is told about the file a shell command wrote", told)
        checks.expect(scratch.DETEKT_RULE in told and scratch.LINT_RULE in told, "with what detekt and lint say of it", told)

        kind, answer = hook("PreToolUse", gradle)
        checks.expect(kind == "refused", "a command that asks for %s is refused while the branch has problems" % ", ".join(scratch.CHECK_TASKS), (kind, answer))
        checks.expect(all(task in answer for task in scratch.CHECK_TASKS) and "the 1 source file this branch changes" in answer, "the answer names the tasks and the one file the branch changes", answer)
        checks.expect(scratch.DETEKT_RULE in answer and scratch.LINT_RULE not in answer, "it holds detekt's findings and not those of lint, which was not asked for", answer)
        checks.expect(hook("PreToolUse", gradle) == (kind, answer), "the same command repeated unchanged gets the same answer")
        checks.expect(hook("PreToolUse", gradle.replace("./gradlew", "ENTANGLER_RUN=1 ./gradlew"))[0] != "refused", "a command that carries ENTANGLER_RUN=1 is let run")

        shell(scratch.CLEAN)
        kind, answer = hook("PreToolUse", gradle)
        ran = answer.split("\n")[0]
        checks.expect(kind == "rewritten" and "testDebugUnitTest" in ran and not any(task in ran for task in scratch.CHECK_TASKS), "once the file is clean the command runs without those tasks", (kind, answer))
        checks.expect("found no problems" in answer.split("\n", 1)[-1], "and only the agent is told why", answer)

        shell(scratch.UNFORMATTED)
        kind, answer = hook("PreToolUse", apply)
        formatter = "'%s' format-changed '%s'" % (scratch.LAUNCHER, worktree)
        checks.expect(kind == "rewritten" and answer.split("\n")[0] == "cd %s && %s" % (worktree, formatter), "%s is swapped for the formatter" % scratch.FORMAT_TASK, (kind, answer))
        output = scratch.launcher("format-changed", worktree)
        checks.expect(scratch.RELATIVE + ": formatted" in output and open(path).read() == scratch.CLEAN, "the formatter rewrites the file as Spotless would", output)
        hook("PostToolUse", apply)
        checks.expect(scratch.launcher("format-changed", worktree).strip() == "", "and says nothing when there is nothing left to format")

        kind, reason = hook("Stop")
        checks.expect(kind != "blocked", "a stop is not blocked once the file is clean", reason)
        recorded = [event["tasks"] for event in scratch.events_of(session) if event.get("tasks")]
        hows = sorted(tasks["how"].split(",")[0] for tasks in recorded)
        checks.expect(hows == ["left out", "left out", "let run", "refused", "refused"], "the event log records two refusals, two commands run without the tasks and one let run", recorded)
    finally:
        if os.path.exists(path):
            os.remove(path)
    checks.finish()


main()
