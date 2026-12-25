# Regression tests that run only locally

These scripts exercise entangler against a built worktree of a large Android project, creating one scratch Kotlin file and removing it afterwards. Module tests cover behavior that does not need that environment.

Use a worktree set aside for the run, with no uncommitted changes or branch changes against the default branch. Both scripts reject uncommitted changes and an existing scratch file; they do not check the branch's base. They start an absent worker and require guidance mode `on`.

| Command | Exercises | Prerequisites |
|---|---|---|
| `python3 regression/shell_session.py <worktree>` | Replayed hook events from a session in the main checkout whose shell edits happen in another worktree; no model call | Synced wiring and built analysis inputs |
| `python3 regression/agent_session.py <worktree> [--harness claude\|codex] [--command <executable>]` | A headless agent asked to write through the shell and leave the file passing analysis | The above, installed hooks and a signed-in harness; Codex hooks already trusted in that home |

The real-agent script also accepts `--model <name>` and `--transcript <file>`. It incurs model usage costs; save and inspect the transcript before treating a failure as a regression.

`shell_session.py` checks:

- Standing guidance names repeated Gradle tasks and the `check` and `format` commands.
- Conflict-marker content produces no guidance; shell edits produce findings at a later event.
- Gradle-task advice reports branch findings once, then reports no problems after correction, without refusing or rewriting commands.
- `check` accepts multiple files; `format` corrects the unformatted scratch file; `verify` agrees with stock detekt and lint on problematic and clean content.
- A clean stop is allowed and the event log records task verdicts.

`agent_session.py` requires recorded hook events, a file with no reported findings and no requests for Gradle tasks the analyzers repeat. `scratch.py` defines the project's scratch location, expected rules and tasks.
