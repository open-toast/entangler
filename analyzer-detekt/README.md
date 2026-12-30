# detekt analyzer

Runs detekt on one Kotlin file using the settings from the project’s detekt task covering that file. Two analyzers share one class loader: `detekt` runs without type resolution; `detekt-tr` resolves types against the module's classpath.

| Half | Sources | Runs in |
|---|---|---|
| Planning: `DetektAnalyzer`, `Variants`, `Unbuilt`, `CompilerErrors`, `DetektBaseline` | `src` | The worker's class loader |
| Settings: `DetektSettings` | `src`, package `settings` | The worker's class loader, shared with the tool half |
| Tool: `DetektTool`, `CompilerPlugins` | `tool`, built as `analyzer-detekt-tool.jar` | A class loader over the detekt jars the build resolved |

See the [analyzer API](../analyzer-api/README.md#the-two-halves-of-an-analyzer) for communication between the halves.

## Planning

The detekt task covering the file supplies its configuration files, baseline, default-config choice and JVM target through [sync](../sync/README.md#which-detekt-task-answers-for-a-file). The baseline is a [slice](../worker/README.md#baselines-and-git) of the task's baseline containing ids with the same file name.

Setups are cached by mode, rule jars, configs, default-config choice, classpath and JVM target. With type resolution, the key also includes compiler arguments, plugins and plugin options.

Worktrees with the same rules and build outputs share a setup because setups belong to a configuration and classpath.

With type resolution:

- The file uses the compiler settings of the Kotlin compile task for its sources: language and API versions, compiler arguments, opt-ins, explicit API mode and compiler plugins.
- Up to 24 Kotlin files are supplied as source, in this order:
  1. Files in the module that the target file references by name.
  2. Files listed in the classpath model as newer than the classes borrowed from another worktree.
  3. The module’s Kotlin files modified since its classes were compiled, and main-source files changed in this checkout in dependency modules.
- The compiler session resolves only packages on its classpath. A file that imports a package declared only in the supplied sources stays `DEGRADED`.
- If unresolved names come from a source set listed as [unbuilt](../worker/README.md#workspace-workspace) in the classpath model, the file’s result is `DEGRADED`. The verdict lists those source sets and reports no errors. Its note starts `not built here:` and names each source set and its Gradle compile task.
- For an unbuilt source set with annotation-processed sources, the verdict also lists the source set if the file has an unresolved name with no matching file at the expected location in the classpath’s source directories. A generated Dagger component is one example. A typo in such a file also produces a not-built result. The named task’s output distinguishes missing generated code from a typo.
- A file in a built source set with generated sources keeps its result. If an unresolved name has no matching source file and belongs to the module, the note and the first reported error for such a name explain that no source file declares it and identify the task that would generate it. This applies to unqualified names from the file’s package and imports from packages present in the module’s sources.
- A file with compiler errors is `DEGRADED`. Its verdict retains every error for `check` to print. For unconfirmed errors, it explains why the build may not report them: uncertain compilation inputs, missing or changing classes, code the build may still need to generate, or referenced classes not built here. The analyzer confirms errors and reports them as `kotlin` findings when the synced build matches the checkout, a lint model covers the sources and the classpath stayed unchanged during the run. If the build may still need to generate code and the file has an unresolved reference, the analyzer reports no compiler findings for that file.
- If a run fails or finds compiler errors while the classpath changes, it returns `FAILED`, marks the result unsettled and reports no results for the file. A changed classpath stamp or removed entry indicates that a build was rewriting classes. The file needs another check.
- A run that ends well returns the same result if a class directory on its classpath [no longer holds](../worker/README.md#workspace-workspace) what it held when the classpath was read. A kept setup does not notice a class added, deleted or compiled again, so the next check uses a new setup.
- If a file compiles for the usual variant but references a package containing a class only on that variant’s classpath, the analyzer also compiles it for each other variant built by a project lint-only task. Errors from those variants become `kotlin` findings naming the variant.

## Tool half

`DetektTool` runs detekt on in-memory Kotlin content using the build's rules, suppression, path filters and baseline matching.

- Cache setups by configuration, plugins and compiler inputs. Syntax-only requests can share a setup; type-resolution requests within a setup take turns.
- Rebuild a failed setup on its next request.
- Reread a rebuilt classpath jar before creating a setup that uses it. This clears the jar’s old entries for every setup in the process. Wait for setup creation to finish and block new setup creation during the reread.
- Return unsuppressed `Error` issues after applying the request's baseline.
- With type resolution, return syntax or compiler errors without running rules. Ignore `SEALED_INHERITOR_IN_DIFFERENT_MODULE`.
- With type resolution, compile with the request's language and API versions, compiler arguments and compiler plugins from the Kotlin compile task covering the file’s sources.
- If content fails to compile alongside supplied sibling sources, retry against the classpath alone and use that result if it compiles.
- For a request with `errorsOnly` enabled, check compilation without running rules.

### Compiler plugins

detekt’s own task does not load compiler plugins and runs rules even when compilation fails. The tool half loads compiler plugins so its compiler errors match the compile task’s errors.

- Plugin jars load in a separate class loader alongside detekt’s compiler. Each `CommandLineProcessor` processes its options, then each registered `CompilerPluginRegistrar` registers its extensions for the setup’s analysis session.
- `kotlin.scripting` and `androidx.compose.compiler.plugins.kotlin` are not loaded. Scripting does nothing for a Kotlin source file. Compose does not declare anything needed by source code. Loading it makes calls to composable functions in the file ambiguous with their compiled copies on the classpath. Errors reported only by the Compose plugin, such as a composable call outside a composable function, are not returned.
- Plugins loaded by build tools reference bundled compiler libraries under the compiler’s package, such as `org.jetbrains.kotlin.com.intellij`. If detekt’s compiler uses the library’s original package, the tool half rewrites those references when loading the plugin’s classes.
- Plugins target a specific compiler version. The tool half skips any plugin that fails to register. If a request fails with plugins loaded, the tool half closes the setup and retries with a new setup without plugins. It retains the new setup. If the retry fails, the request fails.
- The tool half suppresses errors that an omitted plugin could explain, then runs the rules.

| Plugin left out | Errors it accounts for |
|---|---|
| `org.jetbrains.kotlin.parcelize` | `ABSTRACT_MEMBER_NOT_IMPLEMENTED`, `ABSTRACT_CLASS_MEMBER_NOT_IMPLEMENTED` |
| Any other plugin, plugins with missing jars, and plugins disabled after a failure | All |

See [shared helpers](../tool-shared/README.md) for compiler state.

## Sync half

`analyzer-detekt/sync` contains `DetektReader`. This [reader](../sync/README.md#readers) runs in the synced build and reports its version, plugins, jars and tasks, including compiler settings for each typed task. See [what the model holds](../sync/README.md#which-detekt-task-answers-for-a-file). `DetektSections` reads the section back into this module's wiring types.

## Limits

- The compile check for other variants relies on package references in the file. It misses dependencies on the usual variant that do not reference one of its packages, such as a member of a type accessed through another library. It covers only variants built by lint-only tasks. For dependency modules, every variant uses the classes built for the dependency’s usual variant.

See the [worker](../worker/README.md#limits) for limits that type resolution shares with lint.
