# Sync

A sync asks Gradle which files each analyzer covers and which versions, configuration, baselines and rules it uses. The worker shares the resulting model across worktrees with matching build logic.

## What a sync does

1. Find builds by tracked settings scripts under a checkout with `gradlew` at its root. Leave nested builds with their own wrapper alone.
2. Run the checkout's wrapper at low priority, offline first; retry without `--offline` after failure.
3. Apply the shipped init script and Kotlin plugin. Each project's `entanglerModel` task reports configured analysis wiring.
4. Store reports in `var/sync/<repository>/<build>/<logic>.json`.

The Gradle invocation includes:

```sh
./gradlew -p <build> -I <entangler>/build/dist/sync/model.init.gradle entanglerModel \
  -Dentangler.classpath=<entangler>/build/dist/sync/sync.jar \
  -Dentangler.out=<scratch> -Dentangler.root=<checkout> \
  --no-scan --priority low --console=plain -q --offline
```

The reporting tasks do not compile project sources. They resolve only Spotless steps and the buf executable and configuration. Gradle configuration can still compile an out-of-date included build. Each attempt has a 20-minute timeout.

## What the model holds

| Per project | Source |
|---|---|
| detekt version, plugins, tasks, configs, baseline, JVM target and source patterns | `dev.detekt.gradle.Detekt` tasks, `detekt` extension and `detektPlugins` configuration |
| Lint version, config, baseline, custom checks and model locations | Android lint tasks and DSL, `lintChecks` configuration |
| Spotless formats, encoding, line endings, targets, exclusions, steps and libraries | Spotless extension and configured format tasks |
| buf executable, configuration, format enforcement and generated workspace | `bufLint`, `bufFormatCheck` and `writeWorkspaceYaml` tasks |
| Published module jars and main class directories | API-element configurations and the `main` source set |
| Analyzer-only tasks, umbrella tasks and detekt tasks reached by `check` | Lifecycle task dependencies |

### Detekt task selection

The plugin registers tasks a build may never run. Selection uses:

| Mode | Tasks considered |
|---|---|
| Syntax-only | Tasks reached by the project's `check`, or all syntax-only tasks if none are reached |
| Type resolution | Tasks reached by `check`, plus typed tasks whose configs, baseline or default-config choice differ from every syntax-only task |

The first selected task whose sources cover the file supplies its inputs.

### Spotless steps

A step is the configured object, serialized by Gradle and deserialized inside the build's Spotless libraries. Its version, properties and rule sets stay inside that object.

- Paths inside the checkout become relative references. On use, settings come from the current worktree; rule jars use [build-output lookup](../worker/README.md#workspace-workspace). Missing rule jars skip Spotless with a reason.
- External files remain absolute references to Gradle's cache. File-valued strings count too, including the buf executable path.
- Equal serialized steps are stored once, referenced by content ID.

The [Spotless bridge](../bridge-spotless/README.md) defines execution and the protocol.

### buf workspace

The worker sends a workspace archive on buf's standard input, replacing the target file with the content under analysis.

| Build setup | Workspace and configuration |
|---|---|
| Protobuf plugin | Generated `buf.yaml` from the plugin's own generator, plus each protobuf directory under the plugin's assigned name |
| `buf.work.yaml` without the protobuf plugin | Protobuf and buf settings under the project, enumerated by git |
| Otherwise | The same files, with configuration passed as the plugin passes it |

Other files come from the worktree. Generated dependency protobuf under `build/extracted-include-protos/main` can come from another worktree. Failed compilation with missing generated directories produces a degraded result without findings.

Where buf enforces formatting, the worker formats the target alone. Spotless's buf step instead runs through the Spotless bridge. With the protobuf plugin, the generated workspace captures configuration at sync time; a changed local configuration skips buf until another sync. Without that plugin, buf reads the current configuration.

## Which model a worktree uses

| Identity | Inputs |
|---|---|
| Build logic (`<logic>`) | Root build scripts, `gradle.properties`, scripts under `gradle/`, `buildSrc`, known included builds, and the shipped sync script and jar |
| Held tool versions | Catalog keys identified at sync time for Spotless's loaded dependencies and the buf executable |
| Project entry | Current content of the project's build script |

Build-logic identity includes tracked content and uncommitted changes. The build's own settings script and unlisted keys in its catalog are excluded. Detekt, compose rules and Android lint follow the worktree's catalog when the sync identified an unambiguous version reference.

A matching build model answers across worktrees; without one, the newest model answers. Each model keeps up to three build-script variants per project, choosing an exact match or the newest entry. Successful syncs clear worktree views and remove other model files written more than 14 days ago.

## When a sync runs

| Trigger | Scope |
|---|---|
| `bin/entangle sync [<path>]` | All discovered builds in that checkout, immediately; default path is the current directory |
| A changed file, or a file passed to `check`, `verify` or `format` | Background sync of an enclosing build lacking matching logic, project-script content or a module entry |

Automatic syncs run one at a time, at most once per 30 minutes per checkout/build; a failed attempt waits an hour. The single sync executor also serializes explicit requests. Merely starting a session, reading a file, naming a checkout in a command or asking for status starts no sync. A shell edit can trigger one after its changed file is discovered.

`var/log/sync.log` records Gradle output. [Current timings](../bench/README.md#sync-and-update) cover largeapp's builds.

## The sync's code

`sync/model.init.gradle` applies the plugin from the jar named by `entangler.classpath`; both ship in `build/dist/sync/`. Kotlin readers in `sync/` compile against Gradle's API for JVM 17 and Kotlin API 2.3. They inspect build plugins by name because those plugins live in separate class loaders. Nothing is published.

| Tests | Coverage |
|---|---|
| `sync/src/test` | 51 in-process tests with plugin-shaped stand-ins; JaCoCo requires 95% line coverage, measured at 98.8% |
| `worker/src/test` | TestKit builds with real plugins, including a configuration-cache replay with isolated projects |

The Kotlin implementation matched the former Groovy script byte for byte on several builds. Compatibility was checked on Gradle 8.14.6, 9.8.1 and 9.9.4.

## Limits

- Default typed-detekt tasks invoked only by name are excluded when their configuration matches a syntax-only task. Typed detekt also needs a built Android lint model for its classpath.
- Maven-coordinate detekt plugins and lint checks are not fetched, except compose detekt rules. Missing supported artifacts skip analysis with a reason.
- Unreadable Spotless steps skip their format. Build-script-defined step classes cannot be loaded outside Gradle; missing Gradle-cache jars or buf executables require another sync.
- Spotless supports UTF-8 here. Implicit source-set targets cover files present at sync time. Git-derived line endings are treated as `\n`; `ratchetFrom` is not applied.
- With the protobuf plugin, buf versions older than 1.32.0 use an unsupported workspace layout.
- Settings-only build-logic changes do not invalidate a model. A new module is noticed when a file in it needs analysis.
- Lint tasks count wherever registered, regardless of external build-server task selection. Whole-repository checks are project-specific and are not synced.
