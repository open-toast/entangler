# Analyzer API

The contract between the worker and the analyzers it hosts, and between the two halves of an analyzer. An analyzer module depends on this module and on nothing else of entangler.

## An analyzer

| Type | Contract |
|---|---|
| `AnalyzerProvider` | What a module registers in `META-INF/services`. It is handed the `Host` and returns the module's analyzers, and names the module's `SectionParser`s |
| `SectionParser` | Reads the section a module's [sync reader](../sync/README.md#readers) reported for a project, and what its sections share, into the module's own types. The section arrives as a `JsonObject`, since the worker cannot know its shape, and the parser decodes it into a `@Serializable` class of its own with `reported()`, which needs no `@Suppress`; a section of another shape is left out. Parsed once per synced model |
| `Analyzer` | An id, a cost, a `Plan` for a `Target`, and optionally formatting, trimming, releasing and a count of what it keeps. It also says what its findings rest on, how it stands in for its Gradle tasks and what a build resolves for it |
| `Ground` | A fact about content that one analyzer's verdict establishes and other analyzers' findings rest on: that it is source, or that it compiles. The worker believes a finding when every analyzer that ran on the content and establishes a ground it rests on says the ground holds |
| `StandIn` | What an analyzer says of the Gradle tasks that run it: whether it can stand in for them in a project, what they read that it does not, which variants a task asks for, whether a task also judges a project's dependencies, what a deleted file leaves behind, how to read its baseline's entries, and what an agent is told it reports besides and leaves to its tasks |
| `Tooling` | What a build resolved for an analyzer: its tools and jars, the rule jars built in the repository, and the versions a catalog may pin |
| `Target` | A checkout, a path relative to it and the content to analyze, which is never read from disk |
| `Plan` | `NotApplicable`, `Skip` with a counted code and a reason, or `Run` with a fingerprint, the compiler session it keeps and a body |
| `Verdict` | An `Outcome`, findings, a note, whether the run built its session, the compiler errors it vouches for, every compiler error with why a build may not report them, the Gradle tasks its note names and whether a sync is what it lacked, and whether what it read was changing under it |
| `Formatting` | `NotCovered`, `Unable` with a reason, or `Done` with the rewritten content and what could not be corrected |

The worker starts the costliest analyzer first and caches a result by the analyzer's id, the plan's fingerprint, the path and the content. A fingerprint names everything besides the content that decides the result.

To add an analyzer:

1. Create a module with the `entangler.analyzer` plugin and implement `AnalyzerProvider`.
2. Register the class in `META-INF/services/com.toasttab.entangler.analyzer.api.AnalyzerProvider`.
3. To read the Gradle build, nest a `sync` project with the `entangler.sync-half` plugin, implement a [`SectionReader`](../sync/README.md#readers) there, and return a `SectionParser` with the same id from the provider.
4. Add the module to the worker's `runtimeOnly` dependencies, its sync half to the worker's `syncLogic` and its tool half, when it has one, to the worker's `toolHalves`.

An analyzer built outside this repository skips step 4: its jars go in the installation's [`extensions/`](../extensions/README.md).

## What an analyzer asks of the worker

An analyzer reaches the worker through `Host` and nothing else.

| Interface | Gives |
|---|---|
| `FileFacts` | Stamps, existence, content names, text, package and jar listings of files, each read once while the file stays as it is |
| `Build` | The checkout's synced wiring, module classpaths, jars the build resolved, artifacts a worktree built, and what git says differs |
| `Synced` | One sync's answer for a checkout: the nearest project that holds a file, and what a reader's sections share |
| `ToolHalves`, `ToolPool` | The directory of tool-half jars, and isolated class loaders that make and keep tool halves |
| `Scratch`, `KeptTree` | The cache and temporary directories, an empty directory, one-off copies and trees kept per key |
| `Baselines` | A per-file slice of a baseline, given a function that says where the baseline's entries are |
| `Processes` | Commands and git, each with a time limit |
| `Limits` | How many compiler sessions to keep |
| `Memo` | A short-lived memory for facts another program can change |

The wiring a sync reports is data here: `ProjectWiring` with the generic facts, `CompileWiring` with where a project's compile classpath is described, and `ModuleClasspath` with what a lint model says of a source set. `ProjectWiring.section(id)` returns what the analyzer's `SectionParser` made of its section; each analyzer module defines its own wiring types and accessor. The worker reads the model from the [sync](../sync/README.md#what-the-model-holds) and from build outputs.

Shared by analyzers that read Kotlin or Android sources: `named` and `topLevelNames` find the files of a module that a file names, and `isResource`, `configurations` and `sourcesOf` say where a file is in a module.

## The two halves of an analyzer

An analyzer whose tool must run on the jars the analyzed project resolved has two halves. The planning half implements `Analyzer` in the worker's class loader. The tool half implements `ToolHalf` in a class loader over the tool's jars and its own jar, which names it in `META-INF/services/com.toasttab.entangler.analyzer.api.tool.ToolHalf`.

| Type | Contract |
|---|---|
| `ToolHalf<S>` | `analyze` a request; `trim`, `release` and `count` the environments it keeps |
| `ToolRequest<S>` | The file, its content, the checkout, the environment's name and limit, and the tool's settings of type `S` |
| `ToolReply` | A `ToolOutcome`, a note, findings, compiler errors, a rewrite and whether the environment was reused |
| `ToolOutcome` | `TOLD`, `UNSURE` when the tool ran and cannot tell, or `UNABLE` |
| `ToolFinding` | Rule, message, file, line, column and severity |
| `Rewrite` | The file as the tool formats it, and the parts of the tool that changed it |

Both halves load the classes of the `tool` package and of the package of `S` from the worker. Public signatures in those packages use JDK types and each other only. `ContractTest` checks that for the contract, and each analyzer's settings test checks it for its settings with the same code.

A loader makes one tool half for each analyzer id that asks it, so two analyzers of one module share a class loader and each counts its own kept state.
