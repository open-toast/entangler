# Sync

A sync runs Gradle once per build to learn which analyzers cover which files, and with which versions, configuration, baselines and rules. The worker stores the answer as a model and uses it for every worktree whose build logic matches.

## What a sync does

1. Finds the checkout's builds: every tracked settings script under a git checkout that has `gradlew` at its root. A nested build with its own wrapper is left alone.
2. Runs the checkout's wrapper on each build at low priority, first with `--offline` and again without it if that fails.
3. The init script applies the sync plugin, which gives every project an `entanglerModel` task. The task writes down how the project wires each analyzer.
4. The worker stores the result in `var/sync/<repository>/<build>/<logic>.json`.

```sh
./gradlew -p <build> -I <entangler>/build/dist/sync/model.init.gradle entanglerModel \
  -Dentangler.classpath=<entangler>/build/dist/sync/sync.jar \
  -Dentangler.out=<scratch> -Dentangler.root=<checkout> \
  --no-scan --priority low --console=plain -q --offline
```

The tasks do not compile the project's sources. They resolve only what Spotless's steps need, and buf's executable and configuration. Configuring the build can still compile an included build that is out of date. An attempt times out after 20 minutes.

## What the model holds

| Per project | Read from |
|---|---|
| detekt version, plugins, tasks, configs, baseline, JVM target and source patterns | `dev.detekt.gradle.Detekt` tasks, the `detekt` extension and the `detektPlugins` configuration |
| Lint version, config, baseline, custom checks and where lint models are written | Android lint's tasks and DSL and the `lintChecks` configuration |
| Spotless formats with their encoding, line endings, targets, exclusions, steps and libraries | The Spotless extension and its format tasks |
| buf executable, configuration, whether formatting is enforced, and the generated workspace | The `bufLint`, `bufFormatCheck` and `writeWorkspaceYaml` tasks |
| The module's published jars and main class directories | API-element configurations and the `main` source set |
| Which tasks only run analyzers, which umbrella tasks include them, and which detekt tasks `check` reaches | Task dependencies |

### Which detekt task answers for a file

The detekt plugin registers tasks that a build may never run, so only some count:

| Mode | Tasks that count |
|---|---|
| Syntax only | The ones the project's `check` reaches, or all of them if it reaches none |
| Type resolution | The ones `check` reaches, and any whose configs, baseline or default-config choice differ from every syntax-only task |

The first task that counts and whose sources include the file supplies the inputs.

### Spotless steps

A step is stored as the object the build configured. Gradle serializes it, and the [Spotless bridge](../bridge-spotless/README.md) reads it back inside the build's own Spotless libraries, so its version, properties and rule sets travel with it.

- A path inside the checkout is stored relative and resolved in the worktree being checked. Settings files come from that worktree, and rule set jars from whichever worktree has [built them](../worker/README.md#workspace-workspace). If a rule set jar is missing, Spotless is skipped and says why.
- A path outside the checkout stays absolute and points into Gradle's cache. That includes strings that name a file, such as the path to the buf executable.
- Identical steps are stored once, under a hash of their content.

### buf

buf reads a whole workspace, so the worker sends it one as an archive on standard input, with the file being checked replaced by its new content.

| The build | Workspace and configuration |
|---|---|
| Uses the protobuf plugin | The `buf.yaml` the buf plugin generates, and each protobuf directory under the name the plugin gives it |
| Has a `buf.work.yaml` and no protobuf plugin | The protobuf files and buf settings under the project, as git lists them |
| Neither | The same files, with the configuration passed the way the plugin passes it |

The files come from the worktree being checked. Dependency protobuf that Gradle extracted to `build/extracted-include-protos/main` can come from another worktree. If it is missing and buf cannot compile, the result is degraded and has no findings.

Where the build enforces `buf format`, the worker formats the one file. Spotless's buf step is separate and runs through the Spotless bridge. With the protobuf plugin the workspace is a snapshot from sync time, so if buf's configuration has changed since then, buf is skipped until the next sync. Without the plugin buf reads the configuration as it is.

## Which model a worktree uses

| Part of the identity | What goes into it |
|---|---|
| Build logic, the `<logic>` in the file name | Root build scripts, `gradle.properties`, scripts under `gradle/`, `buildSrc`, the included builds found at sync time, and entangler's own sync script and jar |
| Tool versions | The version catalog keys that decided Spotless's dependencies and the buf executable at sync time |
| Project | The content of the project's build script |

The build-logic identity is taken from tracked files with uncommitted changes applied. It leaves out the build's own settings script and every other catalog key. detekt, the Compose rules and Android lint take their versions from the worktree's catalog when a check runs, as long as the sync could tell which catalog key supplies them.

A worktree uses the model whose identity matches its build logic, or the newest model if none matches. A model keeps up to three versions of each project, one per build script it has seen, and answers with the one that matches the worktree's script or else the newest. A successful sync deletes model files more than 14 days old.

## When a sync runs

| Trigger | What is synced |
|---|---|
| `bin/entangle sync [<path>]` | Every build in that checkout, right away |
| A changed file, or a file given to `check`, `verify` or `format` | In the background, the build that holds the file, when the model does not match its build logic or the project's build script, or has no entry for the module |

Background syncs run one at a time, and at most once every 30 minutes for a build in a checkout. After a failure the next attempt waits an hour. Starting a session, reading a file, naming a checkout in a command and asking for status never start a sync.

Gradle's output goes to `var/log/sync.log`. The [performance record](../bench/README.md#sync-and-update) has how long a large project's builds take.

## The code

`model.init.gradle` applies the plugin from the jar named by `-Dentangler.classpath`. Both ship in `build/dist/sync/`, and nothing is published. The plugin runs inside builds that entangler does not own, so it is compiled against the Gradle API for JVM 17 and Kotlin API 2.3, and it finds the other plugins' tasks and extensions by name and reflection, because their classes are in class loaders it cannot see.

| Tests | What they cover |
|---|---|
| `src/test` | The readers, in process, against stand-ins shaped like each plugin. The build requires 95% line coverage |
| `worker/src/test` | TestKit builds with the real plugins, including a configuration-cache run with isolated projects |

Checked on Gradle 8.14.6, 9.8.1 and 9.9.4.

## Limits

- A type-resolution detekt task that `check` does not reach, and that is configured like a syntax-only task, does not count. detekt with type resolution also needs a built lint model for its classpath.
- detekt plugins and lint checks that the build takes from Maven coordinates are not fetched, apart from the Compose detekt rules. When something an analyzer needs is missing, the analyzer is skipped and says why.
- A Spotless step that cannot be read back skips its format. A step class defined in a build script cannot be loaded outside Gradle. If a jar in Gradle's cache or the buf executable has gone, sync again.
- Spotless here assumes UTF-8. A format whose target is a source set covers the files that existed at sync time. Line endings that Spotless would take from git are treated as `\n`, and `ratchetFrom` is ignored.
- With the protobuf plugin, buf before 1.32.0 lays out its workspace in a way that is not supported.
- A change to a settings script alone does not invalidate a model. A new module is picked up when a file in it is first checked.
- Every registered lint task counts, whether or not the repository's PR build runs it.
- Repo checks are not synced. They are [wired by hand](../worker/README.md#repo-checks).
