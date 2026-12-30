# detekt analyzer

Runs detekt on one Kotlin file with the settings of the project's detekt task for that file. Two analyzers share one class loader: `detekt` runs without type resolution; `detekt-tr` resolves types against the module's classpath.

| Half | Sources | Runs in |
|---|---|---|
| Planning: `DetektAnalyzer`, `Variants`, `Unbuilt`, `CompilerErrors`, `DetektBaseline` | `src` | The worker's class loader |
| Settings: `DetektSettings` | `src`, package `settings` | The worker's class loader, shared with the tool half |
| Tool: `DetektTool`, `CompilerPlugins` | `tool`, built as `analyzer-detekt-tool.jar` | A class loader over the detekt jars the build resolved |

See the [analyzer API](../analyzer-api/README.md#the-two-halves-of-an-analyzer) for how the halves talk.

## Planning

The task that covers the file supplies its configs, baseline, default-config choice and JVM target through [sync](../sync/README.md#which-detekt-task-answers-for-a-file). The baseline is a [slice](../worker/README.md#baselines-and-git) of the task's baseline containing ids with the same file name.

| Kept | Key |
|---|---|
| detekt setup | Mode, rule jars, configs, default-config choice, classpath, JVM target, and with type resolution the compiler arguments, plugins and plugin options |

A setup belongs to one configuration and classpath, not to one worktree, so worktrees with equal rules and build outputs share it.

With type resolution:

- The file uses the compiler settings of the Kotlin compile task for its sources: language and API versions, compiler arguments, opt-ins, explicit API mode and compiler plugins.
- Up to 24 Kotlin files are supplied as source, in this order:
  1. Files in the module that the target file references by name.
  2. The files the classpath lists as newer than classes taken from another worktree.
  3. The module's Kotlin files written since its classes were compiled, and the main sources the checkout has changed in the modules it uses.
- The compiler session resolves only packages on its classpath. A file that imports a package declared only in the supplied sources stays `DEGRADED`.
- A file with compiler errors whose unresolved names are declared in the sources of a source set the classpath lists as [unbuilt](../worker/README.md#workspace-workspace) is `DEGRADED` with those source sets in its verdict and no reported errors. Its note starts `not built here:` and names each with the Gradle task that compiles it.
- A file of an unbuilt source set the build generates sources for by annotation processing has that source set in its verdict the same way when it has an unresolved name that no file of the classpath's source directories is where the compiler would look for, such as a generated Dagger component. A typo in such a file is also reported as not built: the named task's output distinguishes the two cases.
- A file of a built source set the build generates sources for keeps its result. When it has such a name that the module itself would hold, used bare from the file's package or imported from a package its sources have, the note and the first error told that names one add that no source file declares it and which task makes it if the build generates it.
- A file with compiler errors is `DEGRADED`. Its verdict keeps every one of them for `check` to print, with why a build may not report them when they are not vouched for: what the file compiles against is not known for certain, the classes it compiles against are missing or were changing, the build may have code yet to generate, or classes they name are not built here. Its errors are vouched for, and told as `kotlin` findings, when the build is synced as the checkout is, a lint model covers the sources and the classpath has not changed under the run. While a build may have code yet to generate, a file with an unresolved reference has none told.
- A run that fails or finds compiler errors while the classpath changes under it, by its stamp or by entries that were there and are gone, answers `FAILED` and unsettled, with nothing of the file: a build was rewriting the classes, and the file is to be checked again.
- A file that compiles for the usual variant is also compiled for each other variant that one of the project's lint-only tasks builds, when it names a package that only the usual variant's classpath has a class of. An error there is a `kotlin` finding that names the variant.

## Tool half

`DetektTool` runs detekt on in-memory Kotlin content using the build's rules, suppression, path filters and baseline matching.

- Cache setups by configuration, plugins and compiler inputs. Syntax-only requests can share a setup; type-resolution requests within a setup take turns.
- Rebuild a failed setup on its next request.
- Read a rebuilt classpath jar again before building a setup over it. That drops the jar's old entries for every setup of the process, so it waits for the requests that are building one, and no request builds one during it.
- Return unsuppressed `Error` issues after applying the request's baseline.
- With type resolution, return syntax or compiler errors without running rules. Ignore `SEALED_INHERITOR_IN_DIFFERENT_MODULE`.
- With type resolution, compile with the request's language and API versions, compiler arguments and compiler plugins, which are those of the Kotlin compile task of the file's sources.
- If content fails to compile beside supplied sibling sources, retry against the classpath alone and use that result if it compiles.
- A request whose settings say `errorsOnly` checks compilation without running rules.

### Compiler plugins

detekt's own task loads no compiler plugins and runs its rules regardless of compiler errors. The tool half loads them so that its compiler errors match those of the compile task.

- Plugin jars load in a class loader of their own beside the compiler detekt runs on. Each `CompilerPluginRegistrar` they name registers its extensions for the setup's analysis session, after each `CommandLineProcessor` has taken its options.
- `kotlin.scripting` and `androidx.compose.compiler.plugins.kotlin` are not loaded. Scripting does nothing for a Kotlin source file. Compose declares nothing a source needs, and with it loaded a call to a composable function of the file is ambiguous with the function's compiled copy on the classpath. The errors only the Compose plugin reports, such as a composable call outside a composable function, are not returned.
- A plugin a build tool loads names the libraries the compiler bundles under the compiler's package, such as `org.jetbrains.kotlin.com.intellij`. Where detekt's compiler has such a library under its own name, the plugin's classes are loaded naming that.
- A plugin is built for one compiler version. One that fails to register is left out. A request that fails with plugins loaded closes the setup and is answered by one built without them, which is kept. If that fails too, the failure is the request's.
- Errors that an omitted plugin may explain are excluded, and the rules run.

| Plugin left out | Errors it accounts for |
|---|---|
| `org.jetbrains.kotlin.parcelize` | `ABSTRACT_MEMBER_NOT_IMPLEMENTED`, `ABSTRACT_CLASS_MEMBER_NOT_IMPLEMENTED` |
| Any other, plugins whose jars are not all there, and plugins closed after a failure | All |

See [shared helpers](../tool-shared/README.md) for compiler state.

## Sync half

`analyzer-detekt/sync` holds `DetektReader`, the [reader](../sync/README.md#readers) that runs in the synced build and reports its version, plugins, jars and tasks, with each typed task's compiler settings; see [what the model holds](../sync/README.md#which-detekt-task-answers-for-a-file). `DetektSections` reads the section back into this module's wiring types.

## Limits

- The Compose compiler plugin is not loaded, so the errors only it reports, such as a composable call outside a composable function, are not reported.
- The compile check for another variant goes by what the file names. It misses a use of something only the usual variant has that names no package of it, such as a member of a type reached through another library, and it covers no variant that no lint-only task builds. A module the project depends on stands for every variant as its usual variant built it.

See the [worker](../worker/README.md#limits) for limits that type resolution shares with lint.
