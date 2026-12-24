# Regression tests that run only locally

These drive a running worker against a registered repository and write one scratch source file into a worktree, which they remove again. They need what a build server does not have: the repository's built worktrees, the installed hooks and, for one of them, a signed-in agent. The unit tests under each module's `src/test` cover what can run anywhere.

| Test | What it drives | Needs |
|---|---|---|
| `python3 regression/shell_session.py <worktree>` | The hook events of a session started in the main checkout whose shell commands change files in `<worktree>`. No model is called | A registered repository and a worktree with no changes of its own |
| `python3 regression/agent_session.py <worktree> [--harness claude\|codex]` | A real headless agent that writes a file through the shell and asks Gradle to check it | The above, the installed hooks and a signed-in harness. Costs a few cents |

Both stop before writing anything when the worktree has changes of its own, because the answers they check are about what the branch changes. Use a worktree set aside for the purpose. The worker's mode must be `on`.

What `shell_session.py` holds the worker to:

1. Problems a shell command wrote are told at a later shell command.
2. A command that asks Gradle for tasks the analyzers stand in for is refused while the branch introduces problems, with those of the analyzers asked for and no others.
3. The same command repeated unchanged gets the same answer, and one that carries `ENTANGLER_RUN=1` is let run.
4. Once the branch introduces nothing, the command runs without those tasks, and only the agent is told.
5. The formatting task is swapped for the formatter, which rewrites the file as Spotless would.
6. A stop is not blocked once the file is clean.

`agent_session.py` holds when the worker answered at least one Gradle request and the file the agent leaves has no problems. The agent decides what it does, so read its run before treating a failure as a regression.

The scratch file, the rules expected to fire on it and the Gradle tasks are the registered repository's, in `scratch.py`.
