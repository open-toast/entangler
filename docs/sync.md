# Sync

A sync asks Gradle how a checkout's builds wire their static analysis: which task analyzes which files, with which configuration, baseline, rule jars and versions. Nothing about a repository is hand-written.

## What a sync does

1. Runs `./gradlew -p <build> -I <entangler>/build/dist/sync/model.init.gradle entanglerModel` in the checkout, at low priority and offline first. A run without `--offline` follows a failure.
2. The init script applies a plugin that registers one task in every project. The task writes what the configured tasks, extensions and configurations already hold. It compiles nothing, and the only dependencies it resolves are those of the Spotless steps, which Spotless resolves as it does for its own tasks, and the executable and configuration of the buf plugin. As with any Gradle command in that checkout, configuration compiles an included build that is out of date.
3. The worker stores the reports as one model in `var/sync/<repository>/<build>/<logic>.json`.

A checkout has one build for each tracked settings script. A nested build with its own wrapper runs on another Gradle and is left alone.

## What the model holds

| Per project | Read from |
|---|---|
| detekt version, plugins and tasks: typed or not, whether `check` runs it, configs, baseline, JVM target, source directories and patterns | Each `dev.detekt.gradle.Detekt` task, the `detekt` extension and the `detektPlugins` configuration |
| Lint: Android Gradle plugin version, config, baseline, custom checks and lint model directories | The Android lint tasks, the `lint` DSL and the `lintChecks` configuration |
| Spotless: each format's targets, line ending and steps, and the jars of Spotless itself | The Spotless formats and the steps of their tasks |
| buf: the executable, the configuration, whether the build has buf check the format, and with the protobuf plugin the workspace the buf plugin makes | The buf plugin's `bufLint`, `bufFormatCheck` and `writeWorkspaceYaml` tasks |
| Jars built for dependents, and main class directories | The `apiElements` configurations and the `main` source set |
| Tasks that only run analyzers, and umbrella tasks that run them among other work | The declared dependencies of lifecycle tasks |

## Spotless steps

A step is the object the build configured, not a description of it. The sync writes each one with Java serialization, which Gradle's configuration cache also relies on, and the worker reads it back on the same Spotless jars the build loaded.

- What a step would do needs no interpretation: its version, properties, rule sets and anything else it was given are inside it, with the jars Spotless resolved for it.
- A file inside the checkout is written relative to the checkout, so every worktree reads the step with its own `.editorconfig`. A jar inside the checkout is the copy that worktree built, or else the most recent copy another worktree built. While no worktree has built it, Spotless is skipped and says so.
- A step can name a file as a path, as the `buf` step names its executable, so a string that names a file outside the checkout counts as one Gradle fetched.
- A model holds each distinct step once. A large project's roughly 1,000 projects with Spotless share three.

## buf

The buf plugin runs buf in one of three ways, and the worker gives buf the same workspace as an archive on its input, so the content under analysis is never written to disk.

| Project | The plugin runs | The archive holds |
|---|---|---|
| With the protobuf plugin | `buf lint <directory>` for each protobuf source directory, in a workspace it sets up under `build/bufbuild` | The `buf.yaml` that the plugin's own generator writes, kept in the model, and the protobuf of each directory of that workspace under the name the plugin gives it |
| With a `buf.work.yaml` | `buf lint` in the project's directory | The protobuf and the buf settings git has under that directory |
| Otherwise | `buf lint --config <configuration>` there | The same, and buf gets that configuration as the plugin passes it |

- The other files of the workspace are read from the worktree. `build/extracted-include-protos/main`, where the protobuf plugin puts the protobuf of a project's dependencies, is the worktree's own or else the most recent copy another worktree built.
- While no worktree has built such a directory, a file that does not compile is degraded and nothing is reported for it, since a failed import may be the missing directory's.
- Where the build has buf check the format, the worker runs `buf format` on the file alone. Where Spotless formats with its `buf` step, the Spotless analyzer runs that step and hands it a copy that holds the content, because the step formats the file at the path it is given.
- A configuration in the checkout goes into the generated `buf.yaml` at the sync. When it changes, buf is skipped for that project until the next sync.

## Which detekt tasks count

The detekt plugin registers a task for every source set and variant, and a build runs few of them.

| Kind | Tasks that analyze a file |
|---|---|
| Without type resolution | Those the project's `check` runs. All of them when it runs none |
| With type resolution | Those `check` runs, and those configured differently from every task without type resolution, which is how a build sets up one that it runs by name |

## Which model a worktree uses

- `<logic>` names the build logic: root build scripts, `gradle.properties`, script plugins under `gradle/`, `buildSrc` and the builds the build includes, as tracked plus uncommitted changes. A worktree with the same build logic uses the same model, whichever worktree it was synced in.
- `<logic>` also names the sync script and the jar of its plugin, so an update of entangler that changes what a sync reports is followed by a sync of each build.
- Settings scripts and version catalogs are left out because they change daily. A new module is synced when a session first changes a file in it. A detekt or lint version follows the worktree's catalog: at the sync the worker records which catalog key pinned the version, found through a library of the tool's Maven group.
- A Spotless step is stored as built, so the catalog keys that pinned the jars Spotless loaded are part of `<logic>` with the versions they pin. A worktree that pins another ktlint or Spotless gets a model of its own. The key that pinned the buf executable counts the same way.
- Inside a model each project is kept per content of its build script, three at most, and a worktree uses the one that matches its file.
- Without an exact match the newest model or entry answers.

## When a sync runs

| Trigger | Where |
|---|---|
| `bin/entangle sync [<path>]` | That checkout, now, every build |
| A session changes a file, by an edit or through the shell, or `check`, `verify` or `format` is given one, and the file's build logic, its project's build script or its module was not synced as the worktree has it | The file's build in that worktree, in the background, one sync at a time, at most once in 30 minutes per build |

Nothing else starts a sync: not `status`, the start of a session, a shell command or reading a file. A session can look around a checkout, the main one included, without Gradle running there. A failed sync is not retried for an hour, and `var/log/sync.log` has what Gradle printed.

On a large project's root build (about 1,000 projects) a sync takes 20 s with Gradle's configuration cache warm for the worktree and about 100 s the first time. A model is 9 MB, and one unused for 14 days is removed.

## The sync's code

`sync/model.init.gradle` only applies the plugin in `sync.jar`, whose path the worker passes. The build puts both in `build/dist/sync`. The plugin is Kotlin compiled from `sync/` against the Gradle API, for JVM 17 and the Kotlin library Gradle carries. Nothing is published. A build's own plugins are loaded by class loaders the sync cannot see, so it reads their tasks and extensions by name.

| Tests | What they run |
|---|---|
| `sync/src/test` | Each reader in the test's JVM, on projects with stand-ins shaped like the detekt, Android lint, buf and Spotless plugins. `check` fails when they run under 95% of the lines |
| `SyncScriptTest` and the analyzer tests in `worker/src/test` | Gradle, through the init script, on builds with the detekt, Spotless, buf, protobuf and Kotlin plugins, once answered from the configuration cache with isolated projects |

The plugin was checked on Gradle 8.14.6, 9.8.1 and 9.9.4.

## Limits

- A build that runs the detekt plugin's default typed tasks by name, without `check` depending on them and without a configuration of their own, gets no typed analysis.
- Type resolution takes its classpath from an Android lint model. A module that does not run Android lint has none, and typed detekt is skipped there.
- A detekt plugin or lint check named by Maven coordinate is not fetched, except the compose rules. The analyzer is skipped for such a project and says why.
- Spotless steps can be read from the Spotless Gradle plugin 7.0 on, the first in which every step can be written and read back. A step made of code in a build script cannot be read outside Gradle. A format with a step that cannot be read is skipped and says why.
- A jar Gradle fetched for a step is read from where Gradle put it. If Gradle's cache drops the jar, Spotless is skipped and says so until the next sync. The same goes for the buf executable.
- With the protobuf plugin, a buf older than 1.32.0 is not read: the plugin sets its workspace up another way.
- A change to buf's settings is not itself analyzed. A Gradle task that runs buf is then left out of what the worker answers for.
- A jar a build adds to configurations named `spotless*` is not part of a step: Spotless has resolved through detached configurations since 8.5.0, so such a jar no longer reaches ktlint in Gradle either.
- A format with no `target` of its own, which Spotless then takes from the source sets, covers the files that existed at the sync.
- A format that takes its line endings from `.gitattributes` is taken to leave `\n`. `ratchetFrom` is not applied: a file is checked whether or not it differs from that ref.
- Lint runs wherever the Android Gradle plugin registers its tasks, whether or not the repository's CI runs them.
- The repo checks are largeapp's and are found by path, not synced.
- A change to build logic made only in a settings script is not noticed until another sync.
- A checkout is worked in only when its Gradle wrapper is at its root. A build with a wrapper of its own in a subdirectory is left alone.
