# Local regression scripts

These scripts run entangler against [todo](todo), a small Android app with Android lint, detekt, detekt with type resolution and Spotless, each with a baseline where the tool has one. They are separate from the modules' test tasks.

Each script copies the app into a repository of its own under `var/regression`, adds a second worktree, builds it and syncs it, so the first run takes a few minutes and needs an Android SDK (`ANDROID_HOME`). They start the worker if it is not running, and the two session scripts need the mode to be `on`. Each writes one scratch Kotlin file into the worktree and removes it afterwards.

| Script | What it does | Needs |
|---|---|---|
| `python3 regression/shell_session.py` | Replays the hook events of a session that runs in the main checkout and edits the other worktree through the shell. No model is called | An Android SDK |
| `python3 regression/agent_session.py [--harness claude\|codex] [--command <executable>]` | Runs a real headless agent that is asked to write a file through the shell and leave it passing analysis | The same, plus installed hooks and a signed-in harness. For Codex the hooks must already be trusted |
| `python3 regression/against_gradle.py` | Runs the app module's own Gradle tasks and compares what they report with what entangler reports. No model is called | An Android SDK, and the time those tasks take |

`agent_session.py` also takes `--model <name>` and `--transcript <file>`. It costs model usage. Save the transcript and read it before treating a failure as a regression.

`shell_session.py` checks that:

- the session-start guidance names the Gradle tasks to skip and the `check` and `format` commands,
- content with conflict markers produces no findings, and a shell edit produces findings at a later event,
- a Gradle command for an analyzer task gets the branch's findings once and "no problems" after the fix, and is never refused or rewritten,
- `check` takes several files and finds the detekt and lint problems planted in the scratch file and none in the fixed one, and `format` fixes the unformatted one,
- a stop with nothing outstanding goes through, and the event log has the verdicts on the Gradle tasks.

`agent_session.py` passes when the worker heard the agent's shell commands, every analyzer checked the final file with outcome `OK` and no findings, and the agent never asked Gradle for an analyzer task. `scratch.py` holds the scratch location, expected rules and tasks, and shared worker helpers.

## Checking the answers against Gradle

`against_gradle.py` runs Gradle's analysis tasks to compare their answers with entangler's:

| Analyzer | Gradle task | Compared |
|---|---|---|
| detekt | `detekt` | Rule, line and column of every error in the task's XML report |
| detekt with type resolution | `detektDebug` | The same |
| Android lint | `lintDebug` | Issue, line and column of every `Error` or `Fatal` issue in the task's XML report |
| Spotless | `spotlessApply` | The file as the task leaves it, against the file as `entangle format` leaves it |

The first three comparisons cover every Kotlin file in the scratch module's main sources, with baselines applied and a planted finding for each analyzer. Run after changes to an analyzer's integration or version, or to the Android Gradle plugin.
