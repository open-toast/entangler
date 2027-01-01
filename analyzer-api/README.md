# Analyzer API

This module defines the contracts between the worker and its analyzers, and between an analyzer’s two halves. Analyzer modules depend on this module alone within entangler.

## An analyzer

| Type | Contract |
|---|---|
| `AnalyzerProvider` | A module registers this provider in `META-INF/services`. Receives the `Host`, returns the module's analyzers and provides the module's `SectionParser`s |
| `SectionParser` | Parses a project section from the module’s [sync reader](../sync/README.md#readers), along with data shared across sections, into the module’s own types. Sections arrive as a `JsonObject` because the worker does not know their structure. The parser uses `reported()` to decode a section into its own `@Serializable` class without `@Suppress`. It skips sections with a different structure. Parsing runs once per synced model |
| `Analyzer` | An id, a cost, a `Plan` for a `Target`, and optional support for formatting, trimming, releasing and counting retained state. It also declares the grounds for its findings, its coverage of Gradle tasks and the tooling the build resolves for it |
| `Ground` | A fact about content that an analyzer establishes and other findings depend on: whether the content is source or compiles. The worker trusts a finding only if every analyzer that ran on the content and checked a required ground confirmed it |
| `StandIn` | Describes the analyzer’s coverage of its Gradle tasks: whether it can replace them in a project, inputs only the tasks read, requested variants, dependency checks, artifacts left by deleted files, baseline parsing, and the additional checks and task-only checks reported to the agent |
| `Tooling` | The tooling a build resolved for an analyzer: its tools and jars, the rule jars built in the repository, and the versions a catalog may pin |
| `Target` | A checkout, a relative path and the content to analyze. The analyzer never reads this content from disk |
| `Plan` | `NotApplicable`, `Skip` with a counted code and a reason, or `Run` with a fingerprint, its retained compiler session and an execution body |
| `Verdict` | An `Outcome`, findings, a note, whether the run built its session, confirmed compiler errors, all compiler errors with reasons the build may not report them, the Gradle tasks named in its note, whether it needed a sync, whether its inputs changed during the run, and whether a file its plan read was written before the run, so that the worker plans again |
| `Formatting` | `NotCovered`, `Unable` with a reason, or `Done` with the rewritten content and any remaining problems |

The worker starts the costliest analyzer first and caches a result by the analyzer's id, the plan's fingerprint, the path and the content. A fingerprint identifies every input besides the content that affects the result.

`Analyzer.reads(target, changed)` says whether a plan of the target can differ once the file at `changed`, a path relative to the checkout, is written and nothing else has changed. The worker asks it when a session edits a file, for each other file the session has changed in that checkout, and plans again only the analyzers that answer true. It must be true for every path the plan reads and wherever that cannot be shown, which is what the default answers. Two answers a plan takes from the worker have their own: `Synced.reads` for the build scripts that decide which synced project answers for a file, and `Build.resyncs` for what decides whether a file's build is synced as the checkout is. `ModuleClasspath.holds`, `within` and `gitReads` answer for a classpath, for the paths a sync names and for what git reads.

A classpath is read from more than it names: a module that lends its test fixtures, one that only another variant compiles against, a path a sync read for a compile task that is not there yet. `ModuleClasspath.reaches` answers for those. It is true for every file of a project that holds something the classpath names or something a sync read for the compile tasks of the file's project, and for any file of the checkout when one of those is in no project with a directory of its own, or when the classpath was read from another checkout or has class directories there.

| Analyzer | What its plan reads in the checkout |
|---|---|
| Spotless | The build scripts of the projects above the file, the jars of Spotless, every file and jar a step of a format that covers the file names, every `.editorconfig` above the file, and git's own files with `.gitignore` and `.gitattributes`, which the ratchet asks git about |
| buf | The build scripts of the projects above the file, the executable, the configuration, each directory of the workspace itself, the protobuf and buf's settings files under them, and git's own files with `.gitignore` and `.gitattributes`, since git lists a project's files |
| detekt | The build scripts of the projects above the file, the jars of detekt and of its rules, and the configs and baseline of the task that reads the file |
| detekt with type resolution | What detekt reads for each typed task that reads the file, with the jars of the compiler plugins; what `Build.resyncs` covers; the Kotlin files of those tasks; everything in the file's module; and every module and path named by the classpath of each of the file's compile tasks and of its lint model: class directories, jars, the model's directory, source directories and what source sets are made from; and what `ModuleClasspath.reaches` covers. A file with no classpath to be found reads any file |
| lint | The build scripts of the projects above the file, the jars of lint, of its checks and of Groovy, the baseline, the configuration, each `lint.xml` above the file below the checkout's top, the version catalog, what `Build.resyncs` covers, everything in the file's module, the resource directories a resource file is read with, every module and path named by the classpaths the file is linted against, and what `ModuleClasspath.reaches` covers. A file with no classpath to be found reads any file |

`Build.resyncs` is true for git's own files, `.gitignore` and `.gitattributes`, a `gradlew`, anything under the `src` of the file's module, whose directories are its source sets, the worker's own files, a build script a project above the file was synced with, a file such a project's sync waits for, any Gradle script, version catalog or properties file, a lint model's `module.xml`, and anything in a `buildSrc` or in a build that one of the builds includes.

To add an analyzer:

1. Create a module with the `entangler.analyzer` plugin and implement `AnalyzerProvider`.
2. Register the class in `META-INF/services/com.toasttab.entangler.analyzer.api.AnalyzerProvider`.
3. To read the Gradle build, nest a `sync` project with the `entangler.sync-half` plugin, implement a [`SectionReader`](../sync/README.md#readers) there, and return a `SectionParser` with the same id from the provider.
4. Add the module to the worker's `runtimeOnly` dependencies, its sync half to the worker's `syncLogic` and its tool half, if any, to the worker's `toolHalves`.

For an analyzer built outside this repository, skip step 4 and put its jars in the installation's [`extensions/`](../extensions/README.md).

## What an analyzer asks of the worker

Analyzers access the worker only through `Host`.

| Interface | Gives |
|---|---|
| `FileFacts` | Stamps, existence, content names, text, package and jar listings of files, each read once while the file remains unchanged. `sourceName` hashes a source file and reads it again only when its device, inode, size, modification time or status change time has changed |
| `Build` | The checkout's synced wiring, module classpaths, jars the build resolved, artifacts a worktree built, and files git reports as changed |
| `Synced` | The synced model for a checkout: the nearest project containing a file, and data shared across a reader’s sections |
| `ToolHalves`, `ToolPool` | The directory of tool-half jars, and isolated class loaders that create and retain tool halves |
| `Scratch`, `KeptTree` | The cache and temporary directories, an empty directory, one-off copies and trees kept per key |
| `Baselines` | A per-file slice of a baseline, given a function that locates the baseline's entries |
| `Processes` | Commands, each with a time limit. `answered` asks git through it: what git printed, null for the exit by which the command says no, and `Unanswered` when git could not be started, had not ended in ten seconds or failed, which is no answer and is not kept. `unanswered` is the plan for a file whose plan got none: a failed run that is `unsettled` and `unanswered`, which the worker plans again |
| `Limits` | How many compiler sessions to keep |
| `Memo` | A short-lived cache of facts another program can change |

Sync reports wiring as data: `ProjectWiring` contains general project information, `CompileWiring` locates the project’s compile classpath description, and `ModuleClasspath` describes a source set from a lint model. Its `ClassListing` names every file under the classpath's class directories and says whether they still hold what was listed. Its `Built` entries name the other source sets whose classes it holds, with their source directories, compile task and when the classes were compiled. `ProjectWiring.section(id)` returns the section parsed by the analyzer's `SectionParser`; each analyzer module defines its own wiring types and accessor. The worker reads the model from the [sync](../sync/README.md#what-the-model-holds) and from build outputs.

Analyzers that read Kotlin or Android sources share these helpers: `named` and `topLevelNames` find module files referenced by name in a file, and `isResource`, `configurations` and `sourcesOf` identify a file’s role in a module.

## The two halves of an analyzer

An analyzer has two halves when its tool must use the jars resolved by the analyzed project. The planning half implements `Analyzer` in the worker's class loader. The tool half implements `ToolHalf` in a class loader containing the tool’s jars and its own jar. The latter registers the tool half in `META-INF/services/com.toasttab.entangler.analyzer.api.tool.ToolHalf`.

| Type | Contract |
|---|---|
| `ToolHalf<S>` | `analyze` a request; `trim`, `release` and `count` the environments it keeps |
| `ToolRequest<S>` | The file, its content, the checkout, the environment's name and limit, and the tool's settings of type `S` |
| `ToolReply` | A `ToolOutcome`, a note, findings, compiler errors, a rewrite and whether the environment was reused |
| `ToolOutcome` | `TOLD`, `UNSURE` when the tool ran but could not determine a result, or `UNABLE` |
| `ToolFinding` | Rule, message, file, line, column and severity |
| `Rewrite` | The formatted file and the tool components that changed it |

Both halves load classes in the `tool` package and the package containing `S` from the worker. Public signatures in those packages use only JDK types and types from those packages. `ContractTest` verifies this for the contract. Each analyzer’s settings test uses the same code to verify its settings.

A loader creates one tool half per requesting analyzer id. Two analyzers from the same module share a class loader but track their retained state separately.
