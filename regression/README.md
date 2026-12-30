# Regression commands

The `regression` module runs entangler against [todo](todo), a small Android app with Android lint, detekt, detekt with type resolution and Spotless, each with a baseline where the tool has one. The app compiles with the parcelize compiler plugin and an opt-in for the whole module. The app's debug classpath includes `debugtools`. No classpath includes `labels` until `against-gradle` adds it. The app has a string resource, test fixtures and an Android library that ships annotations. The regression commands are separate from the modules' test tasks. `todo` has its own Gradle build outside entangler's.

`./gradlew check` runs every command but the unscripted `agent-session`, as the JUnit suite `:regression:regressionTest`:

- Each check is a separate test, named as the command prints it.
- The suite runs an installation Gradle lays out under `regression/build/installation`: the worker's distribution, the to-do app and these commands. Its worker listens on a port of its own, chosen by the checkout's path or named with `-PregressionPort`, keeps its logs, cache and settings under `regression/build/regression-worker`, and is stopped when the suite ends. A worker that runs from the checkout is left alone.
- The worker's JVM and the suite's are measured by JaCoCo, and what they run counts toward the [build's coverage floor](../buildSrc/README.md).
- A command is skipped if the machine lacks a requirement, with the missing requirement reported. When `CI` is set, it fails instead.
- Gradle fetches llmposter's release for the machine and unpacks it under `regression/build/llmposter`.

To run one command by hand against the checkout's own installation:

```sh
bin/entangle build
./gradlew :regression:installDist
regression/build/install/regression/bin/regression against-gradle
```

Each command prints `ok` or `FAIL` for every check, then `all held` or the number of failed checks. It exits with 1 if any check fails. `--help` on a command describes it, with its options and what it checks.

Fixture setup:

- Requires an Android SDK, read from `ANDROID_HOME`, then `ANDROID_SDK_ROOT`, otherwise `~/Library/Android/sdk`.
- Creates a repository and second worktree under `var/regression`, recreating them when `todo` changes.
- Builds and syncs the fixture; the first run can take minutes.
- Starts the worker. Session commands require mode `on`.
- Refuses a worktree with existing changes or scratch files, and removes its scratch files afterwards.

| Command | What it does | Needs |
|---|---|---|
| `shell-session` | Replays the hook events of a session that runs in the main checkout and edits the other worktree through the shell. No model is called | An Android SDK |
| `agent-session` | Runs a real headless agent asked to write a file through the shell and leave it passing analysis | The same, plus installed hooks and a signed-in harness: `--harness claude`, `codex`, `devin`, `agy`, `pi` or `opencode`. For Codex the hooks must already be trusted. Devin is run with every tool call approved and Antigravity in its `auto` mode. pi asks nobody before it runs a tool, and OpenCode runs with a server of its own that approves what its settings do not deny |
| `agent-session --scripted <llmposter>` | Runs the same Claude Code session with scripted responses from [llmposter](https://github.com/SkillDoAI/llmposter) in place of a model. No model is called | An Android SDK, Claude Code, hooks installed for it and llmposter's executable. No sign-in |
| `agent-session --harness pi --scripted <llmposter>` | Runs the same scripted session of pi | An Android SDK, `pi` on the PATH with a Node it runs on, and llmposter's executable. No sign-in and no installed extension |
| `agent-session --harness opencode --scripted <llmposter>` | Runs the same scripted session of OpenCode | An Android SDK, `opencode` on the PATH, and llmposter's executable. No sign-in and no installed plugin |
| `extension` | Copies the sample extension in `regression/extension` into the installation's [`extensions/`](../extensions/README.md): an analyzer, its reader in the sync and its tool half. Checks that `check` prints findings based on the reader's report and the tool half's response from its own class loader, that `status` lists the jars, and that session startup names the reader's task only while the extension is installed. Stops the worker before and after, and removes the jars | An Android SDK |
| `against-gradle` | Runs the app module's own Gradle tasks and compares what they report with what entangler reports. No model is called | An Android SDK, and the time those tasks take |

`agent-session` costs model usage unless it is scripted. Save what the harness printed with `--transcript` and read it before treating a failure as a regression.

## A scripted agent session

With `--scripted`, what the agent does is fixed, so a failure is a regression:

1. The script uses the shell to write a scratch file containing a class that triggers detekt and lint findings.
2. It says it is done. entangler holds the stop and names the file.
3. The script answers the next request only if it contains that line, then writes a class that passes analysis. Without the line, no fixture matches and the session fails.
4. It says it is done again.

The session passes if it passes the unscripted session's checks and receives at least one finding.

- The session runs in a Claude Code home of its own under `var/regression-scripted`, recreated each time. Its settings are entangler's hooks alone, read from the home they are installed for (`CLAUDE_CONFIG_DIR`, else `~/.claude`) and sent to this installation's launcher and port. The source home remains unchanged.
- A pi session runs with a home directory of its own under `var/regression-scripted-pi`, recreated each time. It contains this build's extension where pi expects it, a `~/.entangler/bin/entangle` that runs this installation's launcher, and a `models.json` that sends Anthropic's requests to llmposter. Nothing is read from the person's home, so the session tests the extension in the checkout.
- An OpenCode session runs with a home directory of its own under `var/regression-scripted-opencode`, recreated each time. It contains this build's plugin where OpenCode expects it, a `~/.entangler/bin/entangle` that runs this installation's launcher, and an `opencode.json` whose one provider sends Anthropic's requests to llmposter. OpenCode's free models, model list and update check are turned off, and nothing is read from the person's home. OpenCode's session title request has no tools, matches no fixture and is optional.
- No script turn follows one tool call with another: llmposter 0.5.0 answers a request whose last two user messages are both tool results with 400.
- The fixtures and llmposter's log of each request are kept beside the home, as `fixtures.yaml` and `llmposter.log`.
- llmposter is a separate program under AGPL-3.0. The command starts its executable and talks to it over HTTP. It is not part of entangler and is not distributed with it.

## Checking the answers against Gradle

`against-gradle` runs Gradle's analysis tasks to compare their answers with entangler's:

| Analyzer | Gradle task | Compared |
|---|---|---|
| detekt | `detekt` | Rule, line and column of every error in the task's XML report |
| detekt with type resolution | `detektDebug` | The same |
| Android lint | `lintDebug` | Issue, line and column of every `Error` or `Fatal` issue in the task's XML report. Run twice more for the scratch file that depends on the manifest |
| Spotless | `spotlessApply` | The file as the task leaves it, against the file as `entangle format` leaves it |
| The compile check for another variant | `compileReleaseKotlin` | Line, column and message of every compiler error in a scratch file that uses what only the debug variant compiles against, which entangler reports as `does not compile for release` |
| The same after a build script edit | `compileReleaseKotlin` | The same for a scratch file that also uses a dependency just added to every variant in the app's build script, with no intervening lint run. The build script is put back afterwards |

Coverage:

- Main Kotlin sources: planted findings and baseline filtering for detekt and lint, a lint finding based on resolving a reference to the file's own property, another based on following a class to a base declared in the same file, and a newer platform call that lint allows behind a version check declared in another file of the module. One file compiles only with the module's compiler plugin and opt-in.
- Inputs supplied to lint alongside a main Kotlin file: a string resource supplied with too few values, a library call passed a number outside its annotation's allowed values, and a platform layout inflated with no parent, which lint reports only for a module's own layout.
- Test Kotlin sources: the planted lint error, and a file that uses the module's resources, where lint reports only the finding deferred until reporting.
- Test fixtures: a call lint forbids in main sources and allows in test sources.
- Module build script: lint findings.
- XML resources: error severity, warning exclusion, resource variants, missing defaults and references across layouts.
- Variant classpaths: a debug-only dependency referenced by a source compiled for release, before and after the build script gains a dependency for every variant.
- The manifest and the module's kind: a missing permission and a check lint runs only for an application, then the same file after the manifest requests the permission, before and after a build merges the manifest.
