# Local regression commands

The `regression` module runs entangler against [todo](todo), a small Android app with Android lint, detekt, detekt with type resolution and Spotless, each with a baseline where the tool has one. Its `debugtools` module is on the app's debug classpath alone. Its commands are separate from the modules' test tasks, and `todo` is a Gradle build of its own, not part of entangler's.

Run a command with `./gradlew -q :regression:run --args="against-gradle"`, or after `./gradlew :regression:installDist` as `regression/build/install/regression/bin/regression against-gradle`.

Each command prints `ok` or `FAIL` for every check, then `all held` or how many did not hold, and exits with 1 when any did not. `--help` on a command describes it, with its options and what it checks.

Each command works in a repository of the app under `var/regression` with a second worktree, which it builds and syncs, so the first run takes a few minutes and needs an Android SDK (`ANDROID_HOME`). The repository is kept between runs and made again when the app under `todo` changes. They start the worker if it is not running, and the two session commands need the mode to be `on`. Each writes one scratch Kotlin file into the worktree and removes it afterwards. `shell-session` also writes a scratch layout, and `against-gradle` a second Kotlin file among the module's tests, four scratch layouts and a Kotlin file that uses `debugtools`.

| Command | What it does | Needs |
|---|---|---|
| `shell-session` | Replays the hook events of a session that runs in the main checkout and edits the other worktree through the shell. No model is called | An Android SDK |
| `agent-session` | Runs a real headless agent that is asked to write a file through the shell and leave it passing analysis | The same, plus installed hooks and a signed-in harness. For Codex the hooks must already be trusted |
| `against-gradle` | Runs the app module's own Gradle tasks and compares what they report with what entangler reports. No model is called | An Android SDK, and the time those tasks take |

`agent-session` costs model usage. Save what the harness printed with `--transcript` and read it before treating a failure as a regression.

## Checking the answers against Gradle

`against-gradle` runs Gradle's analysis tasks to compare their answers with entangler's:

| Analyzer | Gradle task | Compared |
|---|---|---|
| detekt | `detekt` | Rule, line and column of every error in the task's XML report |
| detekt with type resolution | `detektDebug` | The same |
| Android lint | `lintDebug` | Issue, line and column of every `Error` or `Fatal` issue in the task's XML report |
| Spotless | `spotlessApply` | The file as the task leaves it, against the file as `entangle format` leaves it |
| The compile check for another variant | `compileReleaseKotlin` | Line, column and message of every compiler error in a scratch file that uses what only the debug variant compiles against, which entangler tells as `does not compile for release` |

The first three comparisons cover every Kotlin file in the scratch module's main sources, with baselines applied and a planted finding for each analyzer. Lint is also compared on the module's build script and on every XML resource of its main sources. Those are the scratch layouts: one with a missing content description, a duplicate id and a hardcoded text, the same layout for a wide screen with nothing to find, one for a wide screen alone, which has no default, and one that places views below a view of the first layout and below a view no layout has, which lint tells apart only by reading the other layouts. The app's build raises the first and third of those to errors; a planted text size in `dp` stays a warning that neither side may report as an error. Of the test sources, only the lint finding planted in the second scratch file is compared: both must report it. Run after changes to an analyzer's integration or version, or to the Android Gradle plugin.
