# Sync

Exports analyzer coverage and inputs from Gradle into models shared by worktrees with matching build logic.

## What a sync does

1. Find each tracked settings script in a checkout with a root `gradlew`. Leave nested builds with their own wrapper alone.
2. Run the root wrapper for each build, one build at a time. Retry online when a failed offline run reports an offline dependency error.
3. Apply `model.init.gradle`, which registers `entanglerModel` in every project. The task reports the project itself and one section for each [reader](#readers) that finds its analyzer wired.
4. Store the model in `sync/<repository>/<build>/<logic>.json` in the [cache directory](../bin/README.md#state-on-disk).

The wrapper is invoked as:

```sh
./gradlew -p <build> -I <distribution>/sync/model.init.gradle entanglerModel \
  -Dentangler.classpath=<jars of <distribution>/sync and of extensions/> \
  -Dentangler.out=<scratch> -Dentangler.root=<checkout> \
  -Dentangler.stamp=<hash of the init script and jars> \
  --no-scan --no-build-cache --console=plain -q --offline
```

It disables Gradle's build cache because another build on the machine can hold the cache lock for its entire run.

`<distribution>` is the installation, or `build/install/worker` in a source checkout. The tasks resolve analyzer jars, rule jars, Spotless dependencies and buf inputs without compiling project sources. The online attempt can download dependencies. Configuration can compile included build logic. Each attempt has a 20-minute limit.

Background refresh follows the [sync triggers and retry limits](#when-a-sync-runs). Configuration failures are reported once to sessions that changed an affected file.

Nothing is stored if build logic, a project's build script or a version catalog was written while Gradle ran, or build logic was deleted. A request for the build that finds this [stops the sync](#when-a-sync-runs); otherwise it is found when Gradle ends. The first sync cannot notice a file deleted from an included build while it runs, because that build was not known when the sync began.

## Readers

The sync's own reader reports information shared by analyzers: the project's path, directory, build script, source sets, included builds, tasks, published jars, class output directories, and compile classpath information from the Android Gradle plugin's lint model tasks.

Each analyzer's part is read by a `SectionReader`:

| Member | Contract |
|---|---|
| `id` | The key of the section in a project's `sections` |
| `owns` | Prefixes of the task types its plugin registers, which the sync never creates |
| `read(ProjectReader)` | A `Section`, or null when the project does not wire the analyzer. It notes in `analysis` each task that only runs the analyzer |
| `Section.entry(TaskGraph)` | The section's JSON, once the task graph is known |
| `Section.shared` | JSON keyed by id and shared by sections across projects, written once per build |

A reader is named in `META-INF/services/com.toasttab.entangler.sync.SectionReader` of a jar on the sync's classpath. It runs inside the synced build's Gradle and can use the Gradle API and this module's public helpers: `ProjectReader`, `TaskGraph`, `trees`, and reflection by name (`read`, `field`, `call`), since a build's plugins are loaded by class loaders the sync cannot see. The sync's classpath is every jar in the distribution's `sync/` and in [`extensions/`](../extensions/README.md). The built-in readers are the `sync` projects nested in `analyzer-lint`, `analyzer-detekt`, `analyzer-spotless` and `analyzer-buf`. In the worker, the analyzer's `SectionParser` reads the section back.

## What the model holds

| Per project | Source |
|---|---|
| detekt version, plugins, tasks, configs, baseline, JVM target and source patterns | `dev.detekt.gradle.Detekt`, the `detekt` extension and `detektPlugins` |
| For each detekt task with type resolution, what its sources are compiled with: language and API versions, compiler arguments, opt-ins and explicit API mode | The detekt task, which the detekt plugin gives the values of the Kotlin compile task of the same sources |
| The compiler plugins of those sources, with their options | `pluginClasspath` and `pluginOptions` of that compile task, which is the `KotlinJvmCompile` task named `compile<Compilation>Kotlin<Target>` for `detekt<Compilation><Target>`. A classpath that declares only the scripting plugin every JVM compilation is given is reported empty and not resolved |
| The jars detekt runs from, and those of its rules | `detektClasspath` and `pluginClasspath` of the project's first detekt task, which the plugin fills from the `detekt` and `detektPlugins` configurations |
| Lint version, config, baseline, custom checks, lint-model locations and whether it also lints the projects it depends on | Android lint tasks, DSL (`checkDependencies` among it) and `lintChecks` |
| The jars lint runs from | `lintTool.classpath` of the project's first task that runs lint, which the Android Gradle plugin fills from its `androidLintTool` configuration (`com.android.tools.lint:lint-gradle`). Without such a task, that configuration |
| Libraries and the lint checks they ship, for a build script newer than the lint model. A project of the build is named, and named again as `fixtures:<path>` when the sources use its test fixtures, as the project itself is when they use its own | The compile classpaths |
| What an Android project's usual variant compiles against and another variant it lints does not, and the reverse, for main sources and unit tests | Both variants' compile classpaths, resolved only when the configurations behind them declare different dependencies. A variant whose classpath Gradle cannot fully resolve is omitted |
| Spotless formats, encoding, line endings, targets, exclusions, steps and libraries | Spotless's extension and format tasks |
| buf executable, config, formatting requirement and generated workspace | `bufLint`, `bufFormatCheck` and `writeWorkspaceYaml` |
| Published jars and main class directories | API-element configurations and the `main` source set |
| Analyzer tasks, umbrella tasks and detekt tasks reached by `check` | Task dependencies |

Model contracts:

- Checkout paths are relative; external paths are absolute.
- Dependency resolution failures produce `unable` notes and permit an online retry after an offline failure.
- A compiler plugin option is `plugin:<plugin id>:<key>=<value>`. A checkout path in its value starts with `<checkout>/`.
- `projects` holds project wiring, with each reader's section under `sections` by the reader's id and the compile classpath facts under `compile`. `shared` holds what sections share between projects, by reader id: for Spotless, its serialized steps. `follows` holds catalog version keys and `format` names the layout: a model in another layout is not read.
- The storage directory identifies the build; each project's `umbrellas` lists task names, and its `compiles` the names of the tasks that compile a source set's Kotlin or Java.
- A project's `builders` names the task that builds each jar it offers its dependents, by the jar: its tasks of the type `org.gradle.jvm.tasks.Jar` are created to see where each writes, in a project that offers a jar. Under `compile`, `writers` lists the names of its tasks that write a lint model, by the type `LintModelWriterTask`, the usual variant's first. An analyzer that lacks such a jar or model [names the task](../worker/README.md#what-an-analyzer-says-when-it-cannot-answer).
- A project's `generates` lists the names of its tasks that generate a source set's sources by annotation processing. They are found by task type: `com.google.devtools.ksp.gradle.KspAATask`, as KSP's Gradle plugin 2.3.14 registers it, and `org.jetbrains.kotlin.gradle.internal.KaptTask`, which the Kotlin Gradle plugin 2.5.0 registers a subclass of. Each is named as the Kotlin compile task of its source set is, with `ksp` or `kapt` for `compile`.

Trees are represented by paths and include/exclude patterns. A source directory set carries its own patterns and its filter's. A predicate, or simultaneous include patterns in both, makes the tree `inexact`; a Spotless format covering such a tree is reported as unread.

### Which detekt task answers for a file

| Kind | Tasks considered |
|---|---|
| Syntax only | Those reached by `check`, or all syntax-only tasks if `check` reaches none |
| Type resolution | Those reached by `check`, plus tasks whose configs, baseline or default-config choice differ from every syntax-only task |

- For each kind, the first task by name covering the file supplies its inputs.
- Differing tasks of one kind prevent Gradle advice for that kind.
- Typed detekt requires lint wiring to count as a repeated task.
- Recognized analyzer tasks are assumed to do no additional work.

### Spotless steps

The sync serializes the configured step objects; the Spotless analyzer's [tool half](../analyzer-spotless/README.md#tool-half) reads them with the build's own Spotless libraries. Identical steps are stored once by content hash.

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

When the build enforces formatting, the buf analyzer also runs `buf format` on the file. Spotless's buf step runs separately, in the Spotless analyzer. A format failure fails the check even when lint succeeded.

## Which model a worktree uses

| Identity | Inputs |
|---|---|
| Build logic | Content of root build and settings scripts, `gradle.properties`, script plugins under `gradle/`, `buildSrc`, and included builds inside the checkout |
| Sync implementation | Sync script and jar |
| Pinned tools | Catalog versions of detekt, the Compose rules and the Android Gradle plugin, and those used for Spotless's loaded dependencies and the buf executable |
| Project variant | Content of the project's build script |

Build logic includes tracked and untracked files, leaving ignored files out. Settings scripts count without lines that include projects. Included builds and pinned catalog keys come from the newest stored model; a build included from outside the checkout does not count. A model holds the analyzers' jars as Gradle resolved them, so a worktree whose catalog pins another version needs a model of its own.

Use the matching model, falling back to the newest. Each model keeps up to three project entries keyed by build-script content. Storing a model removes other models for that build that have received no sync for 14 days. A repository's models are all removed when its main checkout is gone, or when no worker has synced or read them for 14 days.

## When a sync runs

| Trigger | Scope |
|---|---|
| `bin/entangle sync [<path>]` | Every eligible build in the checkout, immediately |
| A changed file, `check` or `format` | Background sync of builds whose wiring is outdated for that file |
| A change to the build logic that no session made, such as a `git pull` or an edit in an IDE | Background sync of builds whose wiring is outdated for the files sessions have asked about in that checkout. The worker [watches](../worker/README.md#watched-directories) the directories of the build logic |

A build is outdated when its logic lacks a matching model or the project's script differs. A directory absent from the model is called `X is not synced` only when `X/build.gradle(.kts)` or the build's settings script was modified after the sync.

Background syncs run one at a time across all checkouts. A build of a worktree is synced at most once every 30 minutes, or an hour after failure. A change to what the sync would read (build logic, the module's build script, the settings script or the module's source sets) permits an earlier one. A sync that stores nothing because files changed can be retried. Session starts, reads, shell paths and status do not start syncs. Gradle output is appended to `sync.log` in the [log directory](../bin/README.md#state-on-disk).

For each build in a worktree, at most one sync runs and one waits:

| A request arrives while | What happens |
|---|---|
| A sync of the build waits | Nothing: the waiting sync reads the files as they are when it starts |
| A sync of the build runs with unchanged inputs | The request is remembered, once. When the sync ends, the request is retried and queues a sync only if the build is still outdated for its file |
| A sync of the build runs and its inputs have changed | The sync is stopped: Gradle and the processes it started are killed and nothing is stored. The remembered request then queues the one sync that follows, which reads the current files |

A running sync's inputs have changed when a file of the build logic is gone, when a file of the build logic, a version catalog, the settings script or the build script of the request's module was written after the sync started, or when that module's scripts or source sets are not what the sync was asked for. Requests waiting for a build also wait for the sync that replaces a stopped one.

## Changing the plugin

The distribution bundles the init script, the sync's jar and the readers' jars in `sync/`. The plugin targets JVM 17 and Kotlin API 2.3 and reads other plugins through reflection.

| Tests | Coverage |
|---|---|
| `sync/src/test`, `analyzer-*/sync/src/test` | The generic reader and each analyzer's reader against plugin stand-ins; `check` enforces 95% line coverage in each module |
| `worker/src/test` | TestKit builds with real plugins, including configuration cache and isolated projects |

Tests run on the wrapper's Gradle only.

## Limits

- detekt 1.x tasks are not recognized.
- A rule jar produced by a project in the build is used as built in a worktree. Until a worktree builds it, analysis is skipped with a note.
- Lint classpath discovery depends on private Android Gradle plugin task properties and the `androidLintTool` configuration.
- Spotless supports UTF-8 here. Git-derived line endings become `\n`, and `ratchetFrom` is ignored.
- With the protobuf plugin, buf before 1.32.0 has an unsupported workspace layout.
- Lint task recognition does not require a task to be reachable from `check`.
- `generates` leaves out KSP 1's tasks, whose type was read from no plugin version, and Java compile tasks that run annotation processors: whether one has processors is known only by creating the task and resolving its processor path.

[Worker limits](../worker/README.md#limits) cover file discovery and type-aware analysis.
