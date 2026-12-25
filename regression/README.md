# Regression tests that need a large Android project

Three scripts that run entangler against a built worktree of a large Android project. Everything that does not need one is covered by the modules' own tests.

Give them a worktree with no uncommitted changes and no commits of its own on top of the default branch. Each script refuses a worktree that has uncommitted changes or a leftover scratch file; none checks the branch. They start the worker if it is not running, and the two session scripts need the mode to be `on`. Each writes one scratch Kotlin file and removes it afterwards.

| Script | What it does | Needs |
|---|---|---|
| `python3 regression/shell_session.py <worktree>` | Replays the hook events of a session that runs in the main checkout and edits another worktree through the shell. No model is called | A synced, built worktree |
| `python3 regression/agent_session.py <worktree> [--harness claude\|codex] [--command <executable>]` | Runs a real headless agent that is asked to write a file through the shell and leave it passing analysis | The same, plus installed hooks and a signed-in harness. For Codex the hooks must already be trusted |
| `python3 regression/against_gradle.py <worktree>` | Runs the scratch module's own Gradle tasks and compares what they report with what entangler reports. No model is called | The same, and the minutes those tasks take |

`agent_session.py` also takes `--model <name>` and `--transcript <file>`. It costs model usage. Save the transcript and read it before treating a failure as a regression.

`shell_session.py` checks that:

- the session-start guidance names the Gradle tasks to skip and the `check` and `format` commands,
- content with conflict markers produces no findings, and a shell edit produces findings at a later event,
- a Gradle command for an analyzer task gets the branch's findings once and "no problems" after the fix, and is never refused or rewritten,
- `check` takes several files and finds the detekt and lint problems planted in the scratch file and none in the fixed one, and `format` fixes the unformatted one,
- a stop with nothing outstanding goes through, and the event log has the verdicts on the Gradle tasks.

`agent_session.py` passes when hook events were recorded, the file ends with no findings and the agent never asked Gradle for an analyzer task. `scratch.py` holds the project's scratch location and the rules and tasks the scripts expect.

## Checking the answers against Gradle

entangler runs the analyzers itself and never asks Gradle for an answer. `against_gradle.py` is the one place Gradle's own tasks are run, to be compared with:

| Analyzer | Gradle task | Compared |
|---|---|---|
| detekt | `detekt` | Rule, line and column of every error in the task's XML report |
| detekt with type resolution | `detektDebug` | The same |
| Android lint | `lintDebug` | Issue, line and column of every error in the task's XML report |
| Spotless | `spotlessApply` | The file as the task leaves it, against the file as `entangle format` leaves it |

The first three are compared for every Kotlin file in the scratch module's main sources, baselines applied on both sides, with a scratch file that has a problem for each of the three so that the comparison is not of nothing with nothing. Run it after changing how an analyzer is driven, and after an analyzer or the Android Gradle plugin changes version.
