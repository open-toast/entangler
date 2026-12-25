# Regression tests that run only locally

These drive a running worker against a registered repository and write one scratch source file into a worktree, which they remove again. They need what a build server does not have: the repository's built worktrees, the installed hooks and, for one of them, a signed-in agent. The unit tests under each module's `src/test` cover what can run anywhere.

| Test | What it drives | Needs |
|---|---|---|
| `python3 regression/shell_session.py <worktree>` | The hook events of a session started in the main checkout whose shell commands change files in `<worktree>`. No model is called | A registered repository and a worktree with no changes of its own, synced with `bin/entangle sync <worktree>` |
| `python3 regression/agent_session.py <worktree> [--harness claude\|codex] [--command <executable>]` | A real headless agent that writes a file through the shell and has to leave it passing static analysis | The above, the installed hooks and a signed-in harness. Costs a few cents |

Both stop before writing anything when the worktree has changes of its own, because the answers they check are about what the branch changes. Use a worktree set aside for the purpose. The worker's mode must be `on`.

What `shell_session.py` holds the worker to:

1. A session that starts in the repository is told which Gradle tasks the analyzers repeat.
2. Nothing is told about a file with conflict markers in it. Problems a shell command wrote are told at a later shell command, an unformatted file with the command that formats it.
3. A command that asks Gradle for those tasks is told what their analyzers find in what the branch changes, each finding once.
4. Once the branch introduces nothing, the agent is told the tasks were not needed.
5. The commands the advice names do what it says: `check` prints what the analyzers find, for one file or several, and `format` rewrites a file as Spotless would. The advice names no other command.
6. `verify` finds the detekt, typed detekt and lint bridges saying what their stock entry points say, of the file with problems and of the file without.
7. No reply refuses or changes a command, and a stop is not blocked once the file is clean.

`agent_session.py` holds when the file the agent leaves has no problems and the agent never asked Gradle for those tasks. The agent decides what it does, so read its run (`--transcript <file>` saves it) before treating a failure as a regression.

The scratch file, the rules expected to fire on it and the Gradle tasks are the registered repository's, in `scratch.py`.
