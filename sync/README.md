# Sync

A sync asks Gradle which analyzers cover which files and with which inputs. The worker stores that wiring as a model, shared by worktrees with matching build logic.

## What a sync does

1. Find each tracked settings script in a checkout with a root `gradlew`. Leave nested builds with their own wrapper alone.
2. Run that wrapper for each build, first offline and again online if that fails for want of something offline. One build is synced at a time: Gradle uses every core to configure a build, so syncs side by side each take as much longer.
3. Apply `model.init.gradle`, which registers `entanglerModel` in every project to report its analyzer wiring.
4. Store the model in `sync/<repository>/<build>/<logic>.json` in the [cache directory](../bin/README.md#state-on-disk).

The wrapper is invoked as:

```sh
./gradlew -p <build> -I <distribution>/sync/model.init.gradle entanglerModel \
  -Dentangler.classpath=<distribution>/sync/sync.jar \
  -Dentangler.out=<scratch> -Dentangler.root=<checkout> \
  -Dentangler.stamp=<hash of the init script and jar> \
  --no-scan --console=plain -q --offline
```

`<distribution>` is the installation, or `build/install/worker` in a source checkout. The tasks resolve the jars detekt, its rules and lint run from, Spotless's dependencies and buf's executable and configuration, without compiling project sources. A project that never ran an analyzer has Gradle download its jars on the online attempt. Configuring the build can compile an out-of-date included build. Each attempt has a 20-minute limit.

A build is synced again as soon as what a sync reads changes again. When Gradle cannot configure the build, a session that changed a file of it is told once what Gradle said went wrong.

Nothing is stored if build logic, a project's build script or a version catalog was written while Gradle ran, or build logic was deleted. The first sync cannot notice a file deleted from an included build while it runs, because that build was not known when the sync began.

## What the model holds

| Per project | Source |
|---|---|
| detekt version, plugins, tasks, configs, baseline, JVM target and source patterns | `dev.detekt.gradle.Detekt`, the `detekt` extension and `detektPlugins` |
| The jars detekt runs from, and those of its rules | `detektClasspath` and `pluginClasspath` of the project's first detekt task, which the plugin fills from the `detekt` and `detektPlugins` configurations |
| Lint version, config, baseline, custom checks and lint-model locations | Android lint tasks, DSL and `lintChecks` |
| The jars lint runs from | `lintTool.classpath` of the project's first task that runs lint, which the Android Gradle plugin fills from its `androidLintTool` configuration (`com.android.tools.lint:lint-gradle`). Without such a task, that configuration |
| Libraries and the lint checks they ship, for a build script newer than the lint model | The compile classpaths |
| Spotless formats, encoding, line endings, targets, exclusions, steps and libraries | Spotless's extension and format tasks |
| buf executable, config, formatting requirement and generated workspace | `bufLint`, `bufFormatCheck` and `writeWorkspaceYaml` |
| Published jars and main class directories | API-element configurations and the `main` source set |
| Analyzer tasks, umbrella tasks and detekt tasks reached by `check` | Task dependencies |

Paths inside the checkout are relative; paths outside it stay absolute. Jars Gradle cannot resolve are reported as `unable` with what it said, and fail an offline attempt so that the online one follows. The stored model has `projects`, `states` for serialized Spotless steps and `follows` for catalog versions. There is no `build` key: the storage directory identifies the build. Each project's `umbrellas` is a list of task names.

Trees are represented by paths and include/exclude patterns. A source directory set carries its own patterns and its filter's. A predicate, or simultaneous include patterns in both, makes the tree `inexact`; a Spotless format covering such a tree is reported as unread.

### Which detekt task answers for a file

| Kind | Tasks considered |
|---|---|
| Syntax only | Those reached by `check`, or all syntax-only tasks if `check` reaches none |
| Type resolution | Those reached by `check`, plus tasks whose configs, baseline or default-config choice differ from every syntax-only task |

For each kind, the first task by name that covers the file supplies its inputs. A file is checked as that one task, so a project whose tasks of a kind differ gets no Gradle advice for that kind. Typed detekt also needs the project's lint wiring to count as a repeated task. A task recognized as an analyzer's is assumed to do nothing else.

### Spotless steps

The sync serializes the configured step objects; the [bridge](../bridge-spotless/README.md) reads them with the build's own Spotless libraries. Identical steps are stored once by content hash.

- Checkout paths are replaced with paths in the worktree being checked. Settings come from that worktree; rule jars can come from another worktree's [build outputs](../worker/README.md#workspace-workspace).
- External paths, including path strings, remain absolute. If a Gradle-cache jar or the buf executable disappears, sync again.
- A missing rule jar skips Spotless with a note. An unreadable step skips its format; a step class defined in a build script cannot be loaded outside Gradle.

### buf

The worker sends buf a workspace archive on standard input, replacing the checked file with its new content.

| Build setup | Workspace |
|---|---|
| Protobuf plugin | Generated `buf.yaml` and protobuf directories under the plugin's names |
| `buf.work.yaml`, without the protobuf plugin | Project protobuf and buf settings listed by git |
| Neither | The same files, with configuration passed as the plugin passes it |

Files come from the current worktree. Extracted dependency protobuf can come from another worktree. If missing dependencies prevent compilation, the result is degraded and reports no findings. With the protobuf plugin, the generated config is a sync-time snapshot: changing its local config skips buf until another sync. Without it, configuration is read as it is.

When the build enforces formatting, the buf analyzer also runs `buf format` on the file. Spotless's buf step runs separately through its bridge. A format failure fails the check even when lint succeeded.

## Which model a worktree uses

| Identity | Inputs |
|---|---|
| Build logic | Content of root build and settings scripts, `gradle.properties`, script plugins under `gradle/`, `buildSrc`, and included builds inside the checkout |
| Sync implementation | Sync script and jar |
| Pinned tools | Catalog versions of detekt, the Compose rules and the Android Gradle plugin, and those used for Spotless's loaded dependencies and the buf executable |
| Project variant | Content of the project's build script |

Build logic includes tracked and untracked files, leaving ignored files out. Settings scripts count without lines that include projects. Included builds and pinned catalog keys come from the newest stored model; a build included from outside the checkout does not count. A model holds the analyzers' jars as Gradle resolved them, so a worktree whose catalog pins another version needs a model of its own.

The matching model answers, otherwise the newest does. Each model keeps up to three variants of a project by build-script content. A model nothing was synced into for 14 days is deleted when another model is stored for the same build.

## When a sync runs

| Trigger | Scope |
|---|---|
| `bin/entangle sync [<path>]` | Every build in the checkout, immediately |
| A changed file, `check` or `format` | Background sync of builds whose wiring is outdated for that file |

A build is outdated when its logic lacks a matching model or the project's script differs. A directory absent from the model is called `X is not synced` only when `X/build.gradle(.kts)` or the build's settings script was modified after the sync.

Background syncs run one at a time, at most once every 30 minutes per build and worktree, or an hour after failure. A change to what the sync would read (build logic, the module's build script, the settings script or the module's source sets) permits an earlier one. A sync that discards its model because files changed can be retried. Session starts, reads, shell paths and status do not start syncs. Gradle output is appended to `sync.log` in the [log directory](../bin/README.md#state-on-disk).

## Changing the plugin

The init script and jar ship in the distribution's `sync/`; nothing is published. The plugin compiles against Gradle for JVM 17 and Kotlin API 2.3. It uses names and reflection to read plugins in class loaders it cannot see.

| Tests | Coverage |
|---|---|
| `sync/src/test` | Readers against plugin stand-ins; `check` enforces 95% line coverage |
| `worker/src/test` | TestKit builds with real plugins, including configuration cache and isolated projects |

Tests run on the wrapper's Gradle only.

## Limits

- detekt 1.x tasks are not recognized.
- A rule jar a project of the build makes is used as a worktree built it; until one has, analysis is skipped with a note.
- The lint tool's classpath is read from a property of the Android Gradle plugin's lint tasks and from a configuration it names, neither of which is public API. Both are as in Android Gradle plugin 9.4 and 9.5.
- Spotless supports UTF-8 here. Git-derived line endings become `\n`, and `ratchetFrom` is ignored.
- With the protobuf plugin, buf before 1.32.0 has an unsupported workspace layout.
- Lint task recognition does not depend on whether a repository runs the task in its PR build.

[Worker limits](../worker/README.md#limits) cover file discovery and type-aware analysis.
