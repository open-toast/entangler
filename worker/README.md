# Worker

`Main.kt` connects harnesses, session tracking, scheduling and workspace models. Connections, analyses and syncs use virtual threads; compiler sessions and shadow files have exclusive locks. Commands, settings and disk state are in [bin](../bin/README.md).

## Transport: `transport`

`Main` loads [harnesses](../harness-api/README.md) with `ServiceLoader`. `Fronts` selects one by name and passes its `Event` to `Guidance`, then renders the returned `Answer` through that harness.

| Entry | Requests |
|---|---|
| Loopback HTTP | POST to `/hook/<name>` with `application/json`, `Host: localhost:<port>` or `127.0.0.1:<port>`, and no `Origin`. Invalid requests get 403 |
| Unix socket | Launcher commands and hooks, benchmark checks, and MCP connections |
| MCP | `static_analysis`, called by the hooks of the harness whose setup uses MCP |

The socket accepts:

```text
HOOK <name>\n<hook JSON>
CMD <words>\n
CHECK <content length in bytes> <absolute path>\n<content>
```

A first byte of `{` starts an MCP connection. `CMD` words are separated by spaces before the first tab and by tabs afterwards. `CHECK` analyzes supplied content without changing the file and returns JSON with timings. A socket hook with an unknown or absent harness name gets `{}`. An unrecognized event gets `{}` and no event-log entry; hook exceptions also get `{}`.

The worker holds an installation lock, binds HTTP before the socket, and exits with a message if the port is taken. Harness setup determines which hooks use the launcher and can start a worker; see [Claude Code](../harness-claude/README.md) and [Codex](../harness-codex/README.md).

## Guidance: `session`

`Guidance` handles a session's events one at a time. `Sessions` keeps each changed file's baseline, latest analysis and reported findings. A baseline is the content before the session first changed the file, taken before the edit or read from the checkout's commit when that event is missing. If git cannot supply it, the file is left out until git can. Reading a file sets no baseline.

| Event | What happens |
|---|---|
| First event in a checkout | Record its commit and the time the session first had to do with it |
| Read | Start analysis in case an edit follows |
| Before an edit | Establish the baseline if needed and analyze the proposed content when the harness can supply it. A refused or failed edit does not replace the file's current state |
| After an edit | Request any needed sync, analyze the file on disk and wait up to `ENTANGLER_EDIT_WAIT_MS` for findings |
| After a shell command | Look for changed files in the checkouts the command concerns, in the background |
| Before a shell command | Report findings from earlier changes and ask `GradleAdvice` about analyzer tasks |
| Prompt | Report late findings and give standing advice if it was not available earlier |
| Stop | Finish any needed checkout scans, read changed files again, wait for analysis and hold the turn once if findings remain |
| Subagent stop | The same for the subagent's files, scanning only a checkout its own shell command may have changed |

A shell command concerns the checkouts it names by path, otherwise those reached by each `cd` the worker can resolve, otherwise its starting checkout. A directory change only the shell can resolve concerns none. `TreeState` takes in a file when it differs from the checkout's commit and was modified after the session entered the checkout, with no modification-time margin, or when a commit made there since changed it. The reflog distinguishes those commits from checkouts, pulls, rebases and resets. A scan takes in at most 40 files and advances past a commit only after processing all its files.

At a Claude Code stop, another scan is needed only after a tool call other than an edit or a read since the last scan started, or when that scan failed or left files for later. The scan after a shell command already counts. Codex stops always scan because its hooks report shell commands and patches only. This distinction comes from `Setup.tellsEveryCall`.

### Subagents

Claude Code sends a subagent's tool calls with the session's id and an `agent_id`. The actor key is the session plus subagent id, or the session alone.

- A file belongs to the actor that last edited it. A file a checkout scan finds new to the session belongs to the subagent whose shell command there started last, while that subagent runs and no scan after the command's end has been taken in; otherwise to the session's own agent.
- Findings on a file are told to its owner on that actor's later tool calls.
- A subagent's stop is held once for its own files. A subagent has stopped when its stop is not held, or when a stop of the session lists background tasks and it is not among those running.
- The session's stop is not held for a file of a subagent that has not stopped.
- When a subagent has stopped, its files are the session's own agent's and what it was told about them is forgotten, so findings left are told at that agent's next tool call or hold its stop.

Codex's hooks carry no subagent id, so every file is the session's.

### Findings

- An edit and a stop plan the baseline and current analyses again, since rules or build outputs may have changed. An agreeing snapshot is retained.
- A finding is introduced when the baseline does not account for its analyzer, rule, message and trimmed source line. Repeated identical findings are counted separately.
- A reply after a tool call holds 15 findings and ends with `and N more` when needed. Only shown findings count as reported; the rest go out with later replies.
- An unreliable baseline withholds that analyzer's findings. A degraded analysis reports nothing, except the compiler errors type-resolution detekt vouches for when the file is new or compiled before the change. A failed Spotless check withholds the file's findings; degraded type-resolution detekt withholds lint's too.
- Once a session has changed more than one file, nothing is subtracted for type-resolution detekt and lint: everything they find in those files counts as introduced.
- Type-resolution detekt compiles a file with what the Kotlin compile task of its sources compiles with: language and API versions, compiler arguments, opt-ins, explicit API mode and compiler plugins, as the [sync](../sync/README.md#what-the-model-holds) reports them. A compiler error that a plugin [the bridge could not load](../bridge-detekt/README.md#compiler-plugins) may account for is no error: it is not told, and neither detekt's findings nor lint's are withheld for it.
- While a build may have code yet to generate for the file's module, no compiler error is told for a file with an unresolved reference, because what the compiler cannot type for want of the missing code gives errors of other kinds on other lines. A file whose references all resolve has every error told.
- A Kotlin file that compiles for the usual variant is also compiled for each other variant that one of the project's lint-only tasks builds, when it names a package that only the usual variant's classpath has a class of. An error there is told as a `kotlin` finding that names the variant: `does not compile for release: Unresolved reference 'tooling'.` What the other variant compiles against is the usual variant's classpath without what a [sync](../sync/README.md#what-the-model-holds) found only the usual variant to have, and with what it found only the other to have, so it is as current as the sync and needs no lint model of that variant.
- While a sync that a changed Kotlin file waits on is under way, what type-resolution detekt says of the file is withheld as pending. The agent is told once that Gradle is being asked how the build is set up, how long that has run and took the last time, and the `check` command that waits for it. Once the sync ends the file is analyzed again and its findings go out with the next reply. A stop waits for the sync within `ENTANGLER_STOP_WAIT_MS`, and holds once with the same line when the sync outlasts that.
- A held stop says one line: how many files have findings, and `check` with up to five of them, named from the session's directory. Past five it names the first five and gives `check` the checkouts. Up to 15 findings it had not told count as reported. It holds only once, by the harness's `stop_hook_active`. Findings gone at a later stop are forgotten, so they can be reported if they return.
- Claude Code gets the line as `hookSpecificOutput.additionalContext`, which continues the turn without showing the person an error. Codex gets it as the `reason` of `decision: block`.

`Wording` renders replies. `Record` writes what each event did to the event log, retaining only the first 300 characters of the first line of an analysis failure's note.

### Memory

| What a session holds | Kept after its last event |
|---|---|
| Which files it changed, reported findings, the checkouts it works in | 12 hours, then the session is forgotten |
| Baseline and current content, analyses and wiring | `ENTANGLER_AGENT_IDLE_MINUTES`, 20 by default |
| The compiler sessions its analyses used, and lint's kept trees for them | The same, unless another session that is not idle uses them too |

After the idle interval, a session releases content, analyses and compiler holds. Its next event rereads changed files against the checkout's commit while retaining reported findings. Pre-existing uncommitted changes then count in full; files git cannot answer for are omitted until another change.

At most `ENTANGLER_AGENT_SESSIONS` agent sessions hold compiler state, 8 by default. Exceeding the limit releases the least recently requesting session's holds. Compiler sessions shared by another holder remain open. A live agent session holds 0.2 to 0.3 GB of compiler state, up to about 2.4 GB for eight sessions in the default 4 GB heap. `check` and benchmark analyses have no agent holder. Per-analyzer capacity and idle limits also apply; see [settings](../bin/README.md#settings).

`status` reports held compiler sessions, cached results, resting agent sessions and releases caused by idle time or capacity.

### Gradle tasks

Standing advice names the analyzer tasks to skip and notes which files lint reads here (Kotlin, a module's own build scripts and its XML resources) and which it does not (Java, Android manifests and resources that are not XML) when lint tasks are among them. Commands always run unchanged. `GradleAdvice` compares the branch with its base on `origin`'s default branch when a command asks for analyzer tasks and every part of the command runs in one checkout.

| Scope | Reasons to withhold advice |
|---|---|
| Whole command | An unfinished merge, rebase, cherry-pick or revert; incomplete git listings; no readable branch base; an unreadable changed source; a build not synced with the checkout's current inputs |
| Individual task | A changed input its analyzers do not check, including a Spotless target of a kind shell scans do not take in; more than 400 changed source files, or 40 for type-aware analyzers; a lint task of a project with `checkDependencies` that the command runs, when the branch changes a source file outside that project; an analyzer unable to check a file or finish in time |

When the only findings predate the branch, the advice says nothing: the Gradle task could still fail. A deleted resource file has nothing to analyze. When a lint task is asked for, lint is run on the files of its name that it leaves behind in the other directories of its resource type, and everything found there counts as the branch's, such as a layout for a wide screen that has lost its default. Task recognition and detekt task selection are described in [sync](../sync/README.md#which-detekt-task-answers-for-a-file).

## Engine: `engine`

### Scheduling and results

`Scheduler` plans `lint`, `detekt-tr`, `detekt`, `buf` and `spotless` in that order and starts each run on its own virtual thread. Identical requests share a run. A result is kept under the analyzer's id, planned fingerprint, relative path and content hash, excluding the worker's build identity. `ResultCache` keeps 4,000 results in memory; failed results are retried. A restart loses them.

An analyzer's first complete run on a `.kt` file is repeated in the background, off the record, to warm the JIT. [Settings](../bin/README.md#settings) control the count. A run exceeding five minutes ends the worker. A hung run blocks requests sharing its compiler session until restart.

### Class loaders and bridges

`Loaders` isolates each tool classpath behind a parent that exposes only the JDK and [bridge-protocol](../bridge-protocol/README.md). Both detekt modes share loaders. Each loader creates its bridge on first use, and each loader pool keeps the two most recently used classpaths, closing older loaders and their bridges once unused. Status and trimming do not create bridges.

| Kept compiler state | Key |
|---|---|
| detekt setup | Mode, rule jars, configs, default-config choice, classpath, JVM target, and with type resolution the compiler arguments, plugins and plugin options |
| Lint environment | Classpath, including lint-model and build-output timestamps |
| Lint's view of a module's resources | The file names in the module's resource directories and the contents of the XML files |

A Spotless run is named by its steps, the files they name and every `.editorconfig` from the file's directory up to the top of the file system, present or not. A change to one of those names a new run, and the [bridge](../bridge-spotless/README.md#settings-files) has its formatters read them again while the class loader stays.

Type-aware runs take turns within a setup or environment. Lint also locks its kept tree. Syntax-only detekt and Spotless can serve concurrent requests; buf starts a process per run. Compiler-session limits are in [bin](../bin/README.md#settings), and bridge details are in [detekt](../bridge-detekt/README.md), [lint](../bridge-lint/README.md) and [Spotless](../bridge-spotless/README.md).

### Baselines and git

- `Baselines` extracts matching entries from detekt and lint baseline files into reusable slices; files with no entries share an empty slice.
- Git status asks for whole untracked directories, then lists their files. Committed content comes through one `git cat-file --batch` process per batch.
- Every git command has a ten-second limit covering its output too, and processes it started are ended with it on timeout.
- Git answers for an unreadable object as for a path absent from the commit. The worker checks such paths in the commit's tree, which a clone without that tree cannot do.

## Workspace: `workspace`

| Part | Responsibility |
|---|---|
| `Worktrees` | Find git checkouts with a root `gradlew`, group linked worktrees and identify files by real path |
| `Wirings`, `Wiring` | Load [synced models](../sync/README.md) and select the project's analyzers |
| `Toolchain` | Read version catalogs and find build outputs in this worktree, otherwise the newest copy in another worktree |
| `ModuleModels` | Read a built lint model's source coverage and assemble the compiler classpath |

A lint model identifies source directories and their kind: main sources, unit tests, instrumented tests, other tests or test fixtures. Lint is told the kind, as the build's lint task tells it. Test fixtures compile like main sources and count as test sources for lint's checks. The model also names the module's kind, which lint is told: a library, or an application or another module built into one, and what else that task gives lint:

| From the lint model | Given to lint |
|---|---|
| The main source providers' resource directories and the artifact's generated ones | The module's resources, for a Kotlin file of the main sources |
| `annotations.zip` of each Android library on the compile classpath | Typedefs and other annotations kept outside the library's classes |
| `coreLibraryDesugaring` and the artifact's lists of desugared methods | Full desugaring with those lists, in place of lint's default |
| `ignoreTestSources`, `ignoreTestFixturesSources` | Lint is not run on a file of those sources |

The classpath includes external jars and the module's compiled classes, including main classes for other source sets. Dependency modules contribute their built jars, or class directories when a jar is absent or older than its Kotlin module marker. Compiler output locations and marker locations are read again after ten minutes.

| Cached data | Refresh and retention |
|---|---|
| Worktree wiring | Refresh in the background after a minute; a completed sync clears it |
| Source-set classpath | Refresh in the background after a second |
| File attributes | Read again after a second |
| File hashes, text and jar listings | Reuse while attributes match |

Wiring views, source-set classpaths, cached hashes, text, jar listings and lint-model coverage are dropped after 30 unused minutes. A refreshed lookup first returns its previous answer, so the first check after a rebuild can use the earlier compiler session. Directory stamps include modification time, size and entry names.

detekt, its rules and lint run from the jars the project's own build resolved, which a [sync](../sync/README.md#what-the-model-holds) reports: files in Gradle's cache, and rule jars a worktree built. The worker fetches nothing. Unresolved or missing analyzer jars skip analysis with a note; sync resolves them.

### The manifest lint reads

A lint task reads the manifest its build has just merged. The worker runs no build, so it gives lint one of these:

| Module | Manifest given | Sure |
|---|---|---|
| A library with one manifest or none | The manifest as it is in the checkout, with the package and SDK levels the lint model names | Always: nothing else is merged into a library's manifest |
| Any other module: an application, or a library with a manifest per build type or flavor | What a build last merged, in this worktree or another | While its own manifests, and for a module that is not a library the main manifests of the modules it uses, hold what they did in the checkout that merged them and were not written after the merge, or hold again what the worker saw them hold when they had not been |

When it is not sure, lint is not told that it was given a manifest, so the checks that need one beside the file are left out, and a run in which a check reads the merged manifest is `DEGRADED` with the reason: the file's lint findings are withheld until a build merges the manifests again. Every manifest that decides this is part of the run's fingerprint.

Lint models and lint reports use the same XML parser, which refuses a document type.

## Stats

`Stats` records in memory and writes new values every ten minutes and at shutdown to [JSON-lines logs](../bin/README.md#state-on-disk). A series joins its name and dimensions with `|`:

Each JSON line contains `at` (Unix milliseconds), `series`, `count`, `mean`, `highest` and an encoded HdrHistogram with two significant digits. `bin/entangle stats [hours]` merges histograms and prints count, mean, p50, p90, p99 and maximum, converting `µs` series to milliseconds.

| Series | Measures |
|---|---|
| `hook µs` by harness and event | Time inside the worker, without transport or process starts |
| `analysis µs` by analyzer, outcome and session reuse | Run time, including setup and waiting for a compiler session |
| `plan µs`, `wait for a thread µs` by analyzer | Input planning and thread-start delay |
| `requests` by analyzer and source | Memory hit, shared run, new run or skip |
| `sessions built` by analyzer and reason | `first use`, `inputs changed`, `closed idle` or `evicted` |
| `edit replies\|complete`, `edit replies\|late\|<analyzers>` | Whether analysis finished within the edit reply |
| `gap before a check µs`, `jobs under way at a check` | Idle time and concurrency |
| `sessions active within a minute`, `content bytes` | Load. The bytes are the analyzed content's as UTF-8 |
| `tree state after a shell command µs`, `tree state at stop µs` | Checkout scans |
| `findings told`, `gradle tasks` | Findings by analyzer and task requests by verdict |
| `heap used MB`, `collecting µs per half minute` | Heap and collection time while hooks are active |

## Limits

- Shell scans take in `.kt`, `.kts`, `.java`, `.proto`, `.toml`, `.gradle` and the XML resources of a source set (`src/<source set>/res/<type>/*.xml`). They list at most 5,000 files in new directories. Source reads ignore files over 1,000,000 bytes, and checkout lookup excludes `build/`.
- Files are kept by real path, but a link itself belongs to no checkout, nor does anything behind a linked directory leading outside one.
- Type-aware analysis needs built lint models and compiled classes. Files of the root project get no type-aware analysis. A dependency's directory is taken to be its Gradle path, so dependencies in nested builds or custom directories contribute nothing, and type-aware analysis is withheld for files that need them.
- The Compose compiler plugin is not loaded, so the errors only it reports, such as a composable call outside a composable function, are not told.
- The compile check for another variant goes by what the file names. It misses a use of something only the usual variant has that names no package of it, such as a member of a type reached through another library, and it covers no variant that no lint-only task builds. A module the project depends on stands for every variant as its usual variant built it.
- A Kotlin file sees the other files of its module as the classes the build last compiled, which hold no function bodies, no initializers of properties that are not constants and none of the annotations the compiler drops. Lint and type-resolution detekt are therefore given, as source, up to 24 of the module's Kotlin files that declare at the top level something the file names: first those an import names, then those of its own package and of packages it imports whole. Type-resolution detekt takes the files its module's classes may be behind first, and tries the file alone when it does not compile beside the others. Still read as classes: Java files, a declaration in a directory not named after its package, a member reached without naming anything its file declares at the top level, what those files use of further files, and files beyond the 24. The contents of the files given are part of what a result is kept under.
- A Java class recompiled without rebuilding its jar is not noticed by kept compiler sessions.
- A file is linted as its own module's lint task lints it: against that module's manifest, SDK levels and lint settings. A project that sets `checkDependencies` lints the modules it depends on again as part of itself, and may find there what their own tasks do not. That second judgment is not repeated here, and no advice is given about such a project's lint task when the branch changes files outside it.
- A check that gathers what it finds across files and judges an application by all of it has gathered from one file here, so its issue's findings are left out. A check that judges an application by its build, such as its ProGuard files or its dependencies' manifests and rules, sees none of that here.
- Lint's project holds the file under analysis and nothing else of its module. A lint check whose detector lists the files of the module's directory or source directories is left out, and when a build fails on its issue the analysis says `not checked, because they list the module's files:` with the issues. A lint task finds those. Lint here covers Kotlin files, a module's own Gradle scripts and the XML resource files of its source sets, such as values, layouts, drawables and menus. It does not cover Java, Android manifests or resources that are not XML; compilation and tests are outside entangler.
- For a Kotlin file of a module's main sources lint looks resources up in the module's own resource directories, as the module's lint task does: string formats, view ids and layouts of another module or a library are not there. A file of test sources or test fixtures gets no resources, as it gets none in the build. `InflateParams` is left out for a layout the module's resources do not have, which the lint task also leaves out.
- The build's own list of desugared methods is used only when it desugars the core library. Otherwise lint's bundled list of backported methods stands in for it.
- Lint is told the scope of what it was given, inferred as an editor's lint infers it for an open file. Each lint issue declares the scopes it can be told from, so lint leaves out the checks that need more: for a Kotlin file or a resource file, those that need a module's sources and resources together, such as `InconsistentLayout` and `UnusedResources`. A lint task finds those.
- A resource file is given with the other XML resource files of its source set and of `main`, and lint is told it has all the module's resources. Checks across them, such as `UnknownId`, `NotSibling` and `DuplicateIncludedIds`, run on that set, and only findings in the file itself are reported. Ids that only a dependency declares are not there, as they are not for a module's lint task. The classes a resource file names are looked up on the module's classpath. A `MissingClass` whose class a source file of the module is named after is left out, because lint is given no sources with a resource file.
- Restarting the worker drops Codex's MCP connection. An open Codex session has no hooks until restarted, and session-start guidance arrives with the first turn.

See [sync limits](../sync/README.md#limits) for unsupported wiring.
