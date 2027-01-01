# Regression commands

The `regression` module runs entangler against [todo](todo), a small Android app with Android lint, detekt, detekt with type resolution and Spotless, with baselines for the tools that support them. The app compiles with the parcelize compiler plugin and an opt-in for the whole module. The app's debug classpath includes `debugtools`. No classpath includes `labels` until `against-gradle` adds it. The app has a string resource, test fixtures and an Android library that ships annotations. `todo` has its own Gradle build outside entangler's.

Beside the app, `todo` holds one of each shape of build that entangler once answered wrongly for:

| Shape | Where |
|---|---|
| An Android library with a resource its Kotlin names, two packages, a Kotlin source directory of another name (`src/main/code`) and a call of a library API kept to its group | `notes` |
| Test fixtures with a dependency only they have, whose `internal` declarations the module's tests call | `notes`, on `clock` |
| A test suite with sources in two packages, a source directory the build adds (`src/journeyTest/shared`), the module's test fixtures and a component annotation processing generates | `notes`, `journeyTest` |
| Lint checks held by a project of the build, one of which lists the module's files | `checks`, through `lintChecks` of `notes` |
| A JVM module with the lint plugin and test fixtures, used by another JVM module's unit tests | `clock`, `agenda` |
| A test suite that uses the test fixtures of another project, in a module whose build script changes after its lint models were written | `notes`, `journeyTest`, on `clock` |
| A JVM module without the lint plugin, with two packages | `tally` |
| A version catalog and an included build of conventions | `gradle/libs.versions.toml`, `conventions` |
| A detekt rule held by a project of the build, which asks whether the compiler has a called function from source | `rules`, through `detektPlugins` of `app` |
| Spotless that ratchets from a commit and leaves a lint unreported, over a file that commit has with a violation and such a lint | `agenda` |
| A detekt task of the root project over the settings scripts of every build in the checkout, which the build works out from a tree as it is configured | The root `build.gradle.kts`, on `settings.gradle.kts` and `conventions/settings.gradle.kts` |

Gradle configures `todo` with projects isolated from each other (`-Dorg.gradle.unsafe.isolated-projects=true`), which `ShapesTest` holds it to: no build script reads another project.

`./gradlew check` runs every command but the unscripted `agent-session`, as the JUnit suite `:regression:regressionTest`:

- Each check is a separate test with the same name the command prints.
- Gradle installs the worker distribution, the to-do app and these commands under `regression/build/installation` for the suite. The suite starts a separate worker on a port selected from the checkout's path or specified with `-PregressionPort`. This worker stores its logs, cache and settings under `regression/build/regression-worker`. The suite stops it when finished and leaves any worker running from the checkout alone.
- JaCoCo measures coverage in both the worker and suite JVMs. Both count toward the [build's coverage floor](../buildSrc/README.md).
- The suite starts from nothing an earlier run left: Gradle deletes the installation's `var`, with the to-do app's worktrees and what they built, and the worker's logs, cache and settings before the tests run. A run then passes or fails as it does on a machine that has never built the app.
- The suite skips commands if the machine lacks a requirement and reports what is missing. When `CI` is set, missing requirements cause failures instead.
- Gradle fetches llmposter's release for the machine and unpacks it under `regression/build/llmposter`.

To run one command by hand against the checkout's own installation:

```sh
bin/entangle build
./gradlew :regression:installDist
regression/build/install/regression/bin/regression against-gradle
```

Each command prints `ok` or `FAIL` for every check, then `all held` or the number of failed checks. It exits with 1 if any check fails. Run a command with `--help` to see its options and checks.

You need an Android SDK. The fixture setup checks `ANDROID_HOME`, then `ANDROID_SDK_ROOT`, then `~/Library/Android/sdk`. Session commands require mode `on`.

The fixture setup:

1. Creates a repository and second worktree under `var/regression`, recreating them when `todo` changes.
2. Builds and syncs the fixture. The first run can take minutes.
3. Starts the worker.

Commands refuse worktrees with existing changes or scratch files and remove their own scratch files afterwards.

| Command | What it does | Needs |
|---|---|---|
| `shell-session` | Replays the hook events of a session that runs in the main checkout and edits the other worktree through the shell. Does not call a model | An Android SDK |
| `agent-session` | Runs a headless agent with instructions to write a file through the shell and fix all analysis findings | The same, plus installed hooks and a signed-in harness: `--harness claude`, `codex`, `devin`, `agy`, `pi` or `opencode`. For Codex the hooks must already be trusted. The command approves every Devin tool call and runs Antigravity in `auto` mode. pi runs tools without prompting for approval. OpenCode uses a separate server that approves tool calls unless its settings deny them |
| `agent-session --scripted <llmposter>` | Runs the same Claude Code session with scripted responses from [llmposter](https://github.com/SkillDoAI/llmposter) in place of a model. Does not call a model | An Android SDK, Claude Code, hooks installed for it and llmposter's executable. No sign-in |
| `agent-session --harness pi --scripted <llmposter>` | Runs the same scripted session in pi | An Android SDK, `pi` on the PATH with a compatible Node version, and llmposter's executable. No sign-in and no installed extension |
| `agent-session --harness opencode --scripted <llmposter>` | Runs the same scripted session in OpenCode | An Android SDK, `opencode` on the PATH, and llmposter's executable. No sign-in and no installed plugin |
| `extension` | Copies the sample extension in `regression/extension` into the installation's [`extensions/`](../extensions/README.md): an analyzer, its reader in the sync and its tool half. Checks that `check` prints findings based on the reader's report and the tool half's response from its own class loader, that `status` lists the jars, and that session startup names the reader's task only while the extension is installed. Stops the worker before and after, and removes the jars | An Android SDK |
| `against-gradle` | Runs the app module's own Gradle tasks and compares their findings with entangler's. Does not call a model | An Android SDK, and the time those tasks take |

`agent-session` costs model usage unless it is scripted. Save the harness output with `--transcript` and read it before treating a failure as a regression.

## The shapes of a build

`ShapesTest` runs with the suite, in a worktree of its own (`var/regression/todo-shapes`) so that what a failed case leaves behind is not in the way of the commands. It builds the shapes but for the test suite, which it leaves unbuilt, has Gradle fetch what the suite compiles against, and syncs. Without the fetch, an offline sync on a machine that never resolved the suite's classpath leaves those jars out of the model without saying so, and the suite's comparison names them.

Each case puts the build in the state an answer was wrong in and reads what `check` prints:

| Case | Holds when |
|---|---|
| Internal declarations of test fixtures | A unit test and a suite file that call them compile |
| A dependency's test fixtures | A JVM module's unit test that imports them compiles |
| A string added after the resource class was generated | The file is `not analyzed yet`, with the task that generates the class |
| Another package of an unbuilt suite, and a source directory the build adds to it | A suite file that imports from either compiles |
| What annotation processing generates for the suite | The file is `not built here`, with the task that builds the suite |
| A library API kept to its group | Lint reports `RestrictedApi` |
| Lint checks of a project of the build | Lint reports the planted issue |
| A check that lists the module's files | Its issue is reported in a file where it listed none, and withheld and named with the lint task where it did |
| A build script a checkout changed, whose sync fails | Lint and detekt with type resolution skip the file and say when the sync failed |
| A suite file that uses another project's test fixtures, once the module's changed build script is synced | Detekt with type resolution analyzes it, and reports the compiler error of a file beside it as a finding |
| A file of a JVM module without the lint plugin | Detekt with type resolution analyzes it |
| A file that imports another package of its module, in a module whose release resource class is generated and whose release classes are not compiled | Detekt with type resolution reports nothing for release and says `not checked for release`, with the task that compiles it |
| A file that imports another package of its module, while the module's class directory is there with no class in it, as during a build | Detekt with type resolution says the module's classes are not built here, with the compile task, and prints no compiler error |
| A file of an Android module that uses a JVM project whose jar is not built, synced while the jar is not there, with projects isolated from each other and without | Detekt with type resolution says the project's classes are not built here, with the compile task, and once the jar is built the file is taken to compile against what Gradle gives its compile task, in Gradle's order, with no sync between |
| A file that uses a project only debug compiles against, with both variants built, after the checkout changed a source of a JVM project they use and its jar was built again, and then after that source was written once more | Detekt with type resolution reports the compiler errors for release as findings while the jar is newer than the source, and says `not checked for release` with the source once it is not |
| A file that imports a package its module gained after its classes were compiled | Detekt with type resolution says the module's classes are behind the new file, with the class directory that is behind and the task that writes it, and prints no compiler error |
| A file that calls a function of a JVM project whose return type the checkout changed since the project's jar was built, and then the same once the jar is built again | Detekt with type resolution says the project's classes are behind the changed file, with the jar and the task that writes it and the error the file has beside that file, and prints no compiler error. Once the jar is built it reports that error as the file's own |
| The same through a type the file does not name, with a hundred more files written in the project since its jar was built | Detekt with type resolution keeps the classes of all those files from the compiler, reads the changed file as source once the compiler says it cannot access its class, and says the file is not analyzed yet with the error it then has. Once the jar is built it reports that error as the file's own |
| A file that calls a top-level function of a JVM project whose parameters the checkout changed since the project's jar was built, and then the same once the jar is built again | Detekt with type resolution answers as for a changed member: the project's classes are behind the changed file, with the jar, the task that writes it and the error the file has beside that file, and no compiler error is printed. Once the jar is built it reports that error as the file's own |
| A unit test that calls a function of its module's main sources whose return type the checkout changed since they were compiled, and a unit test that reads a property of its module's test fixtures whose type changed, each then once more after the build | Detekt with type resolution reports the compiler error at once, and the same error and finding once the classes are compiled: the source sets are compiled as the test is |
| A unit test beside a changed file of its module's test fixtures, which compile against a project the unit tests do not | Detekt with type resolution says the test fixtures are behind the changed file and prints no compiler error |
| A file as the commit Spotless ratchets from has it | Spotless reports nothing, and `spotlessCheck` passes |
| The same file with a line added | Spotless reports the violation the file held before and not the lint the build leaves unreported, and `spotlessCheck` fails |
| A settings script made after the sync, in a directory of no build, which the root project's detekt task reads | `check` has the build synced again, which lists the task's files, and reports what `:detekt` fails on |

One case asks Gradle, through an init script and without running them, for the files that each detekt, Spotless and lint analysis task reads, and has `check` answer for every such file: each analyzer must say something of every file that a task of it reads which the project's `check` runs, or for detekt without type resolution any task where `check` runs none. What a build wrote and what is under a hidden directory is left out. A lint task whose files Gradle cannot name before a build has written what the task resolves is left out too, which in the state the suite leaves the worktree in is the lint tasks of the Android modules.

The rest compare, for one compile task of each shape, what the worker's `classpath` command says of a file with what Gradle gives the task: its libraries, friend paths, output directory and source files, which an init script has a task print without compiling. An entry of one is in the other when it is the same file or when the other holds all its classes among the worktree's own. For the classpaths a sync read from a compile task, the files both name are in one order, and each file of the worktree that Gradle gives the task and a build has written is there under its own name: a jar does not stand in for the class directories it is made from. Every difference is a sentence that names the entry. One comparison covers every shape with the classpath a sync read from the compile task, which detekt with type resolution uses, and allows no difference. The others compare the classpath of the lint model, which lint uses (`classpath <file> lint`). The differences they found when they were written are listed at the end of `ShapesTest.kt`, and a comparison fails on any other.

## A scripted agent session

With `--scripted`, the agent follows a fixed script, so a failure is a regression:

1. The script uses the shell to write a scratch file containing a class that triggers detekt and lint findings.
2. The script attempts to end the session. entangler blocks it and reports the file name.
3. The script answers the next request only if it contains that line, then writes a class that passes analysis. Without the line, no fixture matches and the session fails.
4. The script attempts to end the session again.

The session must pass the unscripted session's checks and receive at least one finding.

- Each session gets a fresh Claude Code home under `var/regression-scripted`. The command copies only entangler's hook settings from `CLAUDE_CONFIG_DIR`, or `~/.claude` if unset, and points them to this installation's launcher and port. It leaves the source home unchanged.
- Each pi session gets a fresh home directory under `var/regression-scripted-pi`. It contains this build's extension where pi expects it, a `~/.entangler/bin/entangle` that runs this installation's launcher, and a `models.json` that sends Anthropic's requests to llmposter. The session reads nothing from your home directory, so it tests the extension in the checkout.
- Each OpenCode session gets a fresh home directory under `var/regression-scripted-opencode`. It contains this build's plugin where OpenCode expects it, a `~/.entangler/bin/entangle` that runs this installation's launcher, and an `opencode.json` with a single provider that sends Anthropic's requests to llmposter. The command disables OpenCode's free models, model list and update check. The session reads nothing from your home directory. OpenCode's session title request has no tools, matches no fixture and is optional.
- The script never makes tool calls in consecutive turns: llmposter 0.5.0 returns 400 if the last two user messages in a request are both tool results.
- The command saves the fixtures and llmposter's request log beside the home as `fixtures.yaml` and `llmposter.log`.
- llmposter is a separate program under AGPL-3.0. The command starts its executable and talks to it over HTTP. It is not part of entangler and is not distributed with it.

## Checking the answers against Gradle

| Analyzer | Gradle task | Compared |
|---|---|---|
| detekt | `detekt` | Rule, line and column of every error in the task's XML report |
| detekt with type resolution | `detektDebug` | The same. A scratch file calls a function of a class of its own source set that it does not name and a function of a module the app uses: the app's own rule must be reported for the second call alone, by both |
| Android lint | `lintDebug` | Issue, line and column of every `Error` or `Fatal` issue in the task's XML report. Run twice more for the scratch file that depends on the manifest |
| Spotless | `spotlessApply` | File contents after the task runs, compared with file contents after `entangle format` runs |
| The compile check for another variant | `compileReleaseKotlin` | Line, column and message of every compiler error in a scratch file that uses debug-only dependencies. entangler reports these errors as `does not compile for release` once release is built here, and says `not checked for release` with the task while it is not |
| The same after a build script edit | `compileReleaseKotlin` | The same for a scratch file that also uses a dependency just added to every variant in the app's build script, with no intervening lint run. The command restores the build script afterwards |

Coverage:

- Main Kotlin sources: planted findings and baseline filtering for detekt and lint, a lint finding based on resolving a reference to the file's own property, another based on following a class to a base class declared in the same file, and a newer platform call that lint allows behind a version check declared in another file of the module. One file compiles only with the module's compiler plugin and opt-in.
- Inputs supplied to lint alongside a main Kotlin file: a string resource supplied with too few values, a library call passed a number outside its annotation's allowed values, and a platform layout inflated with no parent. Lint reports the layout issue only for the module's own layouts.
- Test Kotlin sources: the planted lint error, and a file that uses the module's resources and triggers only a finding that lint defers until reporting.
- Test fixtures: a call lint forbids in main sources and allows in test sources.
- Module build script: lint findings.
- XML resources: error severity, warning exclusion, resource variants, missing defaults and references across layouts.
- Variant classpaths: a debug-only dependency referenced by a source compiled for release, before and after the build script gains a dependency for every variant.
- The manifest and module type: a missing permission and a check lint runs only for an application, then the same file after the manifest requests the permission, before and after a build merges the manifest.
