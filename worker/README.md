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
HOOK <name>[\t<cwd>]\n<hook JSON>
CMD <words>\n
CHECK <content length in bytes> <absolute path>\n<content>
```

`ASK ` before any of these ends the reply with a line that holds the byte 0x1E alone. The launcher asks this way and takes a reply without that line as no answer.

A first byte of `{` starts an MCP connection. `CMD` words are separated by spaces before the first tab and by tabs afterwards. `CHECK` analyzes supplied content without changing the file and returns JSON with timings. A socket hook with an unknown or absent harness name gets `{}`. An unrecognized event gets `{}` and no event-log entry; hook exceptions also get `{}`.

The worker holds an installation lock, binds HTTP before the socket, and exits with a message if the port is taken. Harness setup determines which hooks use the launcher and can start a worker; see [Claude Code](../harness-claude/README.md), [Codex](../harness-codex/README.md) and [Devin](../harness-devin/README.md).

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

A reply waits only for the files of the agent whose event it answers, in the checkouts the event concerns: the ones a shell command concerns, the one the event was sent from, and those of the files it names. The end of a turn or of a subagent waits for every file of that agent. The event's thread plans the analyses of the files the event names. The session's other files in the same checkout are planned again off the events' threads, four files at a time across sessions, and files in other checkouts are left as they are. A look at a checkout the event does not concern is taken in by the look's own thread. No event holds the session while it waits for a look, an analysis, a sync or Gradle advice, so one agent's events are not kept waiting by another's files. An analysis that was not planned when a reply was due counts as pending, under the name `plan` in the event log.

A shell command concerns the checkouts it names by path, otherwise those reached by each `cd` the worker can resolve, otherwise its starting checkout. A directory change only the shell can resolve concerns none. `TreeState` takes in a file when it differs from the checkout's commit and was modified after the session entered the checkout, with no modification-time margin, or when a commit made there since changed it. The reflog distinguishes those commits from checkouts, pulls, rebases and resets. A scan takes in at most 40 files and advances past a commit only after processing all its files.

At a Claude Code stop, another scan is needed only after a tool call other than an edit or a read since the last scan started, or when that scan failed or left files for later. The scan after a shell command already counts. Codex stops always scan because its hooks report shell commands and patches only. This distinction comes from `Setup.tellsEveryCall`.

### Subagents

Claude Code sends a subagent's tool calls with the session's id and an `agent_id`. The actor key is the session plus subagent id, or the session alone.

- A file belongs to the actor that last edited it. A file a checkout scan finds changed belongs to the subagent whose shell command started last, while that subagent runs and no scan of that checkout after the command's end has been taken in. A command counts for the checkouts it names and for the session's other checkouts that no other subagent's command has claimed. With no such subagent, a file new to the session belongs to its own agent and any other keeps its owner.
- Findings on a file are told to its owner on that actor's later tool calls.
- A subagent's stop is held once for its own files. A subagent has stopped when its stop is not held, or when a stop of the session lists background tasks and it is not among those running.
- The session's stop is not held for a file of a subagent that has not stopped.
- When a subagent has stopped, its files pass to the session's own agent and the record of what the subagent was told about them is cleared. Findings that remain are told at that agent's next tool call or hold its stop.

Codex's hooks carry no subagent id, so every file is the session's.

### Sessions in one checkout

A checkout scan finds a changed file without seeing who changed it. Each session's shell commands are remembered per checkout as spans of time, from the event before a command to the event after it. A scan gives a file to a session by when the file was last modified:

| The file was last modified | It belongs to |
|---|---|
| While only one session's shell command ran in the checkout | That session, whichever session's scan finds it |
| While no session's command ran, or while several sessions' did | The session that already has it, if that session sent an event in the last five minutes, otherwise the session whose scan finds it |

- A file a session edits itself is that session's, over any scan, for as long as the session sent an event in the last five minutes.
- A session is not told about a file that has become another session's.
- A command whose end was never reported counts as running until the session's next prompt or the end of its turn.
- The latest 64 spans per session and checkout are kept apart, and earlier ones as one span.

### Findings

- An edit and a stop plan the baseline and current analyses again, since rules or build outputs may have changed. An agreeing snapshot is retained.
- A finding is introduced when the baseline does not account for its analyzer, rule, message and trimmed source line. Repeated identical findings are counted separately.
- A reply after a tool call holds 15 findings and ends with `and N more` when needed. Only shown findings count as reported; the rest go out with later replies.
- An unreliable baseline withholds that analyzer's findings. A degraded analysis reports nothing, except the compiler errors type-resolution detekt vouches for when the file is new or compiled before the change. A failed Spotless check withholds the file's findings; degraded type-resolution detekt withholds lint's too.
- Once a session has changed more than one file, nothing is subtracted for type-resolution detekt and lint: everything they find in those files counts as introduced.
- Type-resolution detekt compiles a file with what the Kotlin compile task of its sources compiles with: language and API versions, compiler arguments, opt-ins, explicit API mode and compiler plugins, as the [sync](../sync/README.md#what-the-model-holds) reports them. A compiler error that a plugin [detekt's tool half could not load](../analyzer-detekt/README.md#compiler-plugins) may account for is no error: it is not told, and neither detekt's findings nor lint's are withheld for it.
- While a build may have code yet to generate for the file's module, no compiler error is told for a file with an unresolved reference, because the missing generated code causes secondary errors of other kinds on other lines. A file whose references all resolve has every error told.
- A Kotlin file that compiles for the usual variant is also compiled for each other variant that one of the project's lint-only tasks builds, when it names a package that only the usual variant's classpath has a class of. An error there is told as a `kotlin` finding that names the variant: `does not compile for release: Unresolved reference 'tooling'.` The other variant's classpath is the usual variant's without the dependencies a [sync](../sync/README.md#what-the-model-holds) found only the usual variant to have, and with those it found only the other to have. It is as current as the sync and needs no lint model of that variant.
- While a sync that a changed Kotlin file waits on is under way, what type-resolution detekt says of the file is withheld as pending. The agent is told once that Gradle is being asked how the build is set up, how long that has run and took the last time, and the `check` command that waits for it. Once the sync ends the file is analyzed again and its findings go out with the next reply. A stop waits for the sync within `ENTANGLER_STOP_WAIT_MS`, and holds once with the same line when the sync outlasts that. A later stop of the session does not wait for the same sync again.
- A held stop says one line: how many files have findings, and `check` with up to five of them, named from the session's directory. Past five it names the first five and gives `check` the checkouts. Up to 15 findings it had not told count as reported. It holds only once, by the harness's `stop_hook_active`. Findings gone at a later stop are forgotten, so they can be reported if they return.
- A stop with no findings left and no sync awaited is held once for each file, as it is then, that an analyzer answered `DEGRADED` or `FAILED` for. The line names up to five files, what the first analyzer said went wrong, and the Gradle tasks that run those analyzers. A file whose analyzer says its verdict is unsettled, because a build was rewriting the classes the file compiles against, gets a line of its own that says to run `check` on it once the build has ended, in place of the Gradle tasks. Such a verdict is `FAILED`, so it is not kept and the file is analyzed again at the next request. The stop's line in the event log counts the files as `unanalyzed`.
- A stop is not held for a file that is gone when the reply is decided, and says nothing of it: a command can delete a file while the stop waits for its analysis. Each of the agent's files costs one existence check then.
- A stop is not held for a `DEGRADED` or `FAILED` file while a git command holds the index of the file's checkout, as a checkout, reset, merge or stash does while it rewrites the working tree. The lock is `index.lock` in the checkout's git directory, which for a linked worktree is the directory its `.git` file names. The stop's line in the event log still counts the file as `unanalyzed`. The file stays the session's, and the session's files in that checkout are read and planned again at its first event after the lock is gone. A file is spared this way once as it is, so a lock left behind by a command that died holds the next stop.
- A file that type-resolution detekt could not compile because it names declarations of a source set no worktree has built is told with the reply to the edit, or the first reply after its analysis ends: the files, the source sets, such as `the debug test fixtures of <module>`, and the Gradle task that compiles each, as the sync named it. It is told once for a file and what it lacks, and again when that changes. A file told so does not hold the stop as unanalyzed while it stays as it is.
- Claude Code gets the line as `hookSpecificOutput.additionalContext`, which continues the turn without showing the person an error. Codex gets it as the `reason` of `decision: block`. Antigravity gets it as the `reason` of `decision: continue`. pi's extension gets it as the `reason` of `decision: block` and continues the run on it, and OpenCode's plugin continues the session on it the same way.
- Before a tool call in a harness whose agent reads nothing then (`Harness.hearsBeforeTools` is false), the worker gathers no findings and gives no Gradle advice, so what it has to tell arrives with the reply after the call.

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

### What agents are told of check

The standing advice at a session's start and the advice that a command's Gradle tasks repeated the analyzers give the command as `check <file or directory>...` and end with the same two sentences, so that an agent uses `check` for the last check of its work as well as after an edit:

```text
A directory stands for the files under it that the branch changes and an analyzer covers, so check . at the checkout's root checks the whole change. It exits non-zero when something is wrong, and format takes the same arguments.
```

The standing advice gives `format` with the launcher's path. A held stop and the message that files wait on a sync name the files to check and say no more of the command, since they are told again and again. The exit values are in [bin](../bin/README.md#what-check-and-format-say-and-how-they-exit).

### Gradle tasks

Standing advice names the analyzer tasks to skip, says not to run them as a last check of the work either, says that compiler errors in changed Kotlin files are reported too when typed detekt stands in for its tasks, and notes which files lint reads here (Kotlin, a module's own build scripts and its XML resources) and which it does not (Java, Android manifests and resources that are not XML) when lint tasks are among them. Commands always run unchanged. `GradleAdvice` compares the branch with its base on `origin`'s default branch when a command [asks for analyzer tasks](#which-tasks-a-command-asks-for) and every part of the command runs in one checkout.

| Scope | Reasons to withhold advice |
|---|---|
| Whole command | An unfinished merge, rebase, cherry-pick or revert; incomplete git listings; no readable branch base; an unreadable changed source; a build not synced with the checkout's current inputs |
| Individual task | A changed input its analyzers do not check, including a Spotless target of a kind shell scans do not take in; more than 400 changed source files, or 40 for type-aware analyzers; a lint task of a project with `checkDependencies` that the command runs, when the branch changes a source file outside that project; an analyzer unable to check a file or finish in time |

#### Which tasks a command asks for

`gradleAsked` follows the command as the shell would run it, as far as that is certain, and a Gradle invocation is a command whose first word is `gradle`, `gradlew` or a path that ends in one. What it takes for certain:

| Form | Example | Taken as |
|---|---|---|
| Gradle written plainly, after `time`, `nohup`, `exec`, `command`, `caffeinate`, `timeout <time>` or variables set for the one command | `GRADLE_OPTS=-Xmx2g timeout 600 ./gradlew detekt` | `detekt` |
| A redirection, a pipe, the background, a subshell, a group, a line continued with `\`, and the keywords `if`, `then`, `else`, `elif`, `while`, `until`, `do`, `!` before the command | `(./gradlew lint > lint.log 2>&1 &)` | `lint` |
| A variable the command sets to a plain value, with `export` or without, added to with `+=`, written `$G` or `${G}`. Unquoted, its value is split at spaces | `G="./gradlew --offline"; $G :app:detekt` | `detekt` |
| A variable in a task's name | `P=:orders:party-size; ./gradlew $P:detekt` | `:orders:party-size:detekt` |
| A `for` loop over plain words or over such a variable, at most 64 of them, that a `done` ends | `for t in spotlessCheck detekt; do $G $P:$t; done` | Both tasks |
| A script the command writes with `cat > file <<'EOF'` and then runs with `bash`, `sh`, `zsh`, `dash` or `ksh` and the file, or by its path | `cat > final.sh <<'EOF'` ... `EOF`, then `bash final.sh` | The script's tasks |
| A here-document given to such a shell as its script | `bash <<'EOF'` ... `EOF` | The script's tasks |
| A script file that exists when the command is about to run, in the checkout or anywhere else, of at most 65,536 bytes. Run by its path, its name ends in `.sh`, `.bash` or `.zsh` or its first line names one of those shells | `bash build/final.sh`, `sh ./x.sh`, `./x.sh` | The script's tasks |
| A command whose output the shell substitutes or reads as a file | `out=$(./gradlew detekt 2>&1)`, `diff <(./gradlew detekt) expected.txt` | `detekt` |

A script is followed the same way, with no variables from the command that runs it, and of a script only the Gradle that runs whatever its conditions come to is taken: not one after `then`, `else` or a loop's `do`, in a `case` or after `||`. In the command itself such a Gradle is taken, as it was before scripts were read. A relative path is resolved from the directory the command is in then: the session's, or the one a `cd` to a plain path led to. Every script that asks for a task has to run in the command's checkout, by the same reading of its `cd`s as [the command's](#guidance-session).

What it does not take, so that the advice says nothing of those tasks:

| Not taken | Example |
|---|---|
| A variable the command does not set, or sets from a command's output, in an `if`, a `case` or a loop that is not followed, after a pipe or `||`, in a subshell or in the background | `$G detekt`, `P=$(cat module.txt)`, `[ -x gradlew ] \|\| G=gradle` |
| A positional parameter, a default such as `${TASK:-detekt}`, an array, a pattern or a brace expansion | `./gradlew "$@"`, `./gradlew :app:{detekt,lint}` |
| The variable of a loop over anything else, of a loop inside an `if`, `case`, `while` or `until`, and of a loop with no `done`. A task such a loop names plainly is taken | `for t in $(cat tasks.txt); do ./gradlew $t; done` |
| Tasks after `-x` or `--exclude-task`, the value of another option, and a Gradle given `-p`, `-b` or `-c` | `./gradlew test -x :detekt-rules:test` |
| Gradle named in a quoted string, a comment or a here-document that is not run | `git commit -m "run ./gradlew detekt"` |
| A command given to a shell as a string, `eval`, `source`, an alias, `xargs` and the call of a function. A function's body is read where it is written, as if it ran there | `bash -c './gradlew detekt'` |
| A script the command writes any other way, adds to, writes under a condition or writes with an unquoted here-document that holds `$`, a backtick or a backslash. Once the command writes a file it names with a word that is not certain, no script is read from disk | `echo './gradlew lint' > final.sh; bash final.sh` |
| A script after a `cd` only the shell can resolve, a script that is not there or is larger, a script that a script runs, and the ninth script of one command | `cd "$ROOT" && bash final.sh` |
| `~` and `$HOME` in a script's path | `bash ~/final.sh` |

A command that does not end a quote, a substitution or a here-document it begins asks for nothing, and so does one that runs more than 5,000 commands once its loops are followed. The file a script is read from is read once per event and nothing of it is kept or logged.

When the only findings predate the branch, the advice says nothing: the Gradle task could still fail. A deleted resource file has nothing to analyze. When a lint task is asked for, lint is run on the files of the same name that remain in the other directories of the same resource type, such as a wide-screen layout whose default was deleted. Every finding there counts as the branch's. Which of a build's tasks repeat an analyzer, and which detekt task answers for a file, are described in [sync](../sync/README.md#which-detekt-task-answers-for-a-file).

### What an analyzer says when it cannot answer

An analyzer that covers a file and does not answer `OK` gives a note, which `check` prints. Each note names the next step, as words and as the tasks or the sync that `check` [repeats in its last line](../bin/README.md#what-check-and-format-say-and-how-they-exit), or is one of those where the worker knows none. Hooks tell an agent only of `DEGRADED` and `FAILED`, as before.

| Note | Analyzer | Next step |
|---|---|---|
| `no worktree has built a lint model that covers <module>/<source set> (<task> writes it)` | detekt with type resolution, lint | The task, picked among the lint model writers the sync reported by the source set's name: `generate<Variant>LintModel`, with `UnitTest`, `AndroidTest` or `TestFixtures` before `LintModel`, as the Android Gradle plugin 9.5.1 names them. For a source set of another kind of test, and for a sync from before the writers were reported: `(the sync named no task that writes one)` |
| `no worktree has built a lint model for <module> (<task> writes it)` | lint, for a script or a resource | The same, for the main sources |
| `no worktree has built <jar> (<task> builds it)` | detekt and Spotless for a jar of rules, lint for a jar of checks | The task the sync reported for the jar, or `(the sync named no task that builds it)` |
| `not built here: <source sets> (<task> builds them). N compiler errors, first at ...` | detekt with type resolution | The compile tasks |
| `N compiler errors, first at ...` | detekt with type resolution | None but the errors, which `check` prints in full |
| `a build script changed since the build was synced ...`, `... is gone ...: sync again`, `the build was synced before a sync reported ... jars: sync again`, `which Groovy the build runs on is not known until the build is synced again`, `...: run bin/entangle sync` | All | A sync |
| `a build was rewriting the classes this file compiles against: check again once the build has ended` | detekt with type resolution | To let the build end |
| `no worktree has built <modules>, so what the file imports from there is missing: build the module once` | buf | In words: the sync names no task for it |
| `Gradle could not resolve <tool>'s jars: ...`, `the last sync could not read ...` | detekt, lint, Spotless, buf | None: the note carries what Gradle said |
| `<file> is gone, a config of <task>` | detekt | None: the file is to be put back |
| `not inside a synced Gradle module`, `<module> does not run Android lint, whose model is where a classpath comes from`, `the files of the root project are not ones lint is run on here`, `lint check <path> is not one this tool fetches`, `Spotless reads the files of its <format> format as <encoding> ...` | detekt with type resolution, lint, Spotless | None: the worker cannot analyze the file, and the analyzer's Gradle task is what judges it |
| `the Spotless tool half is not built` | Spotless | None here: the installation is incomplete |
| What a tool printed when it failed, `plan failed: ...` | All | None |

## Engine: `engine`

### Scheduling and results

`Main` finds the [analyzers](../analyzer-api/README.md) with `ServiceLoader`, each named by its module in `META-INF/services`, and hands them an `AnalyzerHost`, through which they reach the workspace and nothing else of the worker. `Scheduler` plans them costliest first and starts each run on its own virtual thread. Identical requests share a run. A result is kept under the analyzer's id, planned fingerprint, relative path and content hash, excluding the worker's build identity. `ResultCache` keeps 4,000 results in memory; failed results are retried. A restart loses them.

An analyzer's first complete run on a `.kt` file is repeated in the background, off the record, to warm the JIT. [Settings](../bin/README.md#settings) control the count. A run exceeding five minutes ends the worker: its limit is a [deadline](#deadlines) set when the run starts and cancelled when it ends. A hung run blocks requests sharing its compiler session until restart.

### Tool halves

`Loaders` isolates each tool classpath behind a parent that exposes only the JDK, the [tool-half contract](../analyzer-api/README.md#the-two-halves-of-an-analyzer) and the analyzer's settings package. A loader finds the tool half its jars name with `ServiceLoader` and makes it on first use, once for each analyzer that asks, so the two detekt analyzers share loaders. Each loader pool keeps the two most recently used classpaths, closing older loaders and their tool halves once unused. Status and trimming do not create tool halves.

Type-aware runs take turns within a kept compiler session, and syntax-only and formatting runs can overlap. Compiler-session limits are in [bin](../bin/README.md#settings). What each analyzer keeps, and under which key, is in [lint](../analyzer-lint/README.md), [detekt](../analyzer-detekt/README.md), [Spotless](../analyzer-spotless/README.md) and [buf](../analyzer-buf/README.md).

### Baselines and git

- `BaselineSlices` copies the entries of a baseline that an analyzer's index lists for a file into a reusable slice; files with no entries share an empty slice.
- Git status asks for whole untracked directories, then lists their files. Committed content comes through one `git cat-file --batch` process per batch.
- Every git command has a ten-second limit covering its output too, and processes it started are ended with it on timeout.
- Git answers for an unreadable object as for a path absent from the commit. The worker checks such paths in the commit's tree, which a clone without that tree cannot do.

## Workspace: `workspace`

| Part | Responsibility |
|---|---|
| `Worktrees` | Find git checkouts with a root `gradlew`, group linked worktrees and identify files by real path |
| `Wirings`, `Wiring` | Load [synced models](../sync/README.md), select the project's analyzers and [queue syncs](../sync/README.md#when-a-sync-runs): one thread for all checkouts, and of one build of one checkout at most one sync running and one waiting |
| `Toolchain` | Read version catalogs and find build outputs in this worktree, otherwise the newest copy in another worktree |
| `ModuleModels` | Read a built lint model's source coverage and assemble the compiler classpath |

A lint model names a project of the build, or its test fixtures, as a library with a jar in Gradle's transform cache, which Gradle deletes in time. When that jar is gone, `ModuleModels` puts on the classpath, in order:

1. For a project's main classes: what the project offers under the checkout the model was written in, else in this worktree.
2. For test fixtures: the class directories this worktree compiled them to for the model's variant, else the most recently built in another worktree. Another variant's classes are never taken.

The Kotlin files of the fixtures that were written after the classes taken, and that differ from the copy in the worktree that built them, are compiled beside the file. When nothing is found the source set is listed as unbuilt, with its source directories and its compile task. So are the module's own main classes and unit tests when no worktree has them. The classpath's stamp covers what was taken, the stale files and what is unbuilt.

Test fixtures a sync found the sources to use, which no model names, are taken the same way. A source set no lint model covers may use its own module's. Such a source set also compiles against its own classes where a build compiled them, which hold what annotation processing generates for it, and is listed as unbuilt without them when a sync named a task that compiles it. An unbuilt source set of this kind, unbuilt unit tests and unbuilt test fixtures are marked as generated for when a sync found a task that generates their sources: one of the project's [`generates`](../sync/README.md#what-the-model-holds) named as a task that compiles the source set is, but for the first word of its name. A classpath names the source set of this kind that holds its sources as generated for, built or not. A project a sync found the sources to use, which the model does not name, is what it offers in this worktree, and is listed as unbuilt when it offers nothing. Test fixtures have what a sync found for them as well as for main sources.

Of the models that cover a source set in other worktrees, one whose library jars are all there is taken before any that names a jar that is gone.

A test source set also sees the source directories of its module's test fixtures, which the unit-test model does not list.

A lint model identifies source directories and their kind: main sources, unit tests, instrumented tests, other tests or test fixtures. Lint is told the kind, as the build's lint task tells it. Test fixtures compile like main sources and count as test sources for lint's checks. The model also names the module's kind, which lint is told: a library, or an application or another module built into one, and what else that task gives lint:

| From the lint model | Given to lint |
|---|---|
| The main source providers' resource directories and the artifact's generated ones | The module's resources, for a Kotlin file of the main sources, and for one of tests or test fixtures once lint reports on it |
| The class outputs and libraries of a test or test-fixture model | Whether lint is given the module's resource classes for that source set |
| `annotations.zip` of each Android library on the compile classpath | Typedefs and other annotations kept outside the library's classes |
| `coreLibraryDesugaring` and the artifact's lists of desugared methods | Full desugaring with those lists, in place of lint's default |
| `ignoreTestSources`, `ignoreTestFixturesSources` | Lint is not run on a file of those sources |

The classpath includes external jars and the module's compiled classes, including main classes for other source sets. Dependency modules contribute their built jars, or class directories when a jar is absent or older than its Kotlin module marker. Compiler output locations come from the lint model at each request. A dependency's Kotlin module markers are remembered while the `META-INF` directories holding them keep their modification times.

| Cached data | Read again |
|---|---|
| Worktree wiring | When a [watched directory](#watched-directories) reports a change to the build logic or a stored model, and when a sync ends |
| A repository's worktree list | When git's worktree bookkeeping changes |
| Source-set classpath | In the background, at a request a second or more after the last read |
| File attributes | At a request a second or more after the last read, or at once for a watched build-logic file or version catalog |
| File hashes, text and jar listings | When attributes differ |

Wiring views, source-set classpaths, cached hashes, text, jar listings and lint-model coverage are dropped after 30 unused minutes. A source-set classpath read in the background first returns its previous answer, so the first check after a rebuild can use the earlier compiler session. Directory stamps include modification time, size and entry names.

### Watched directories

`DirectoryWatcher` registers directories with the JDK's `WatchService` and reads its events on one thread. No native library is used: Linux gets inotify, and macOS the JDK's polling implementation, which reads every registered directory again every two seconds.

| Watched | For | Released |
|---|---|---|
| Each build's root and `gradle/` directory, the directories of followed version catalogs and the directory of each build's stored models. On Linux also `buildSrc` and included builds inside the checkout with their subdirectories, hidden and `build` directories left out | A checkout's wiring. A change that no session event announced reads the build logic again and requests the [sync](../sync/README.md#when-a-sync-runs) that the files sessions asked about need | When the checkout's wiring has gone unused for 30 minutes |
| `.git`, `.git/worktrees` and each directory in it | The repository's worktree list | With the worker |

On macOS `buildSrc` and included builds are not registered, because polling their hundreds of directories costs several percent of a core for each checkout. A checkout that has either reads its build logic again at each changed file, `check` or `format` instead.

A directory covered twice is registered once, and one that appears under a watched tree is registered with its subdirectories. When events are lost, what the directory was watched for is read again. While a directory cannot be registered, the build logic or worktree list is read again at each request. `status` reports the number of registered directories. On a repository with four builds, 1,400 modules and 16 linked worktrees, a checkout registers 10 directories on macOS and the worktree list 18, and polling them takes about half a percent of a core. With the included builds registered, as on Linux, a checkout registers about 600.

Not watched: source directories, whose changes arrive with session events, and module `build` directories. A repository can have over a thousand modules in each of many worktrees, and build outputs are read only at a request, where one attribute read per directory is exact.

### Deadlines

Nothing in the worker wakes on an interval. `Timers` keeps every deadline on one thread that sleeps until the nearest, and each is set by the event it follows:

| Deadline | Set | Moved or cancelled |
|---|---|---|
| A run's five-minute limit | When the run starts | Set again for each JIT warm-up repeat, cancelled when the run ends |
| Worker exit after `ENTANGLER_IDLE_MINUTES` | At start | Moved by each hook event. One that comes while an MCP connection is open does nothing, and the close of a connection sets it again |
| An agent session's rest after `ENTANGLER_AGENT_IDLE_MINUTES` | At the session's first event | Moved by each of its events, cancelled when the session is forgotten |
| Closing compiler sessions and kept trees unused for `ENTANGLER_SESSION_IDLE_MINUTES` | That long after each hook event and each run's end, rounded up to half a minute | Events within one half minute share a deadline |

Done when something happens, with no deadline:

| Work | When |
|---|---|
| Record heap and collection time | At a hook event, when the last record is half a minute old |
| Write stats | At a hook event, when the last writing is ten minutes old, and at shutdown |
| Sweep the scratch directory and the [stored models](../bin/README.md#state-on-disk) of repositories that are gone or unused | At start, and after compiler sessions and kept trees are closed when the last sweep is an hour old |
| Look for a newer version | At start, and at a session start or prompt when the last look is an hour old |

Still measured in time, each because it bounds a wait or a rate that no event ends:

| What | Why |
|---|---|
| Limits on a hook reply, a git command and a tool process | A bounded wait for something that may never answer |
| A build of a worktree syncs at most once in 30 minutes, an hour after a failure | A rate limit on Gradle. [Changed inputs](../sync/README.md#when-a-sync-runs) permit an earlier sync |
| The one-second reuse of file attributes and source-set classpaths | Read only at a request, so no time passes without one |
| Unused cached values, sessions and results are dropped after their retention time | Memory is given back when nothing asks |

detekt, its rules and lint run from the jars the project's own build resolved, which a [sync](../sync/README.md#what-the-model-holds) reports: files in Gradle's cache, and rule jars a worktree built. The worker fetches nothing. Unresolved or missing analyzer jars skip analysis with a note; sync resolves them.

Lint models are read with an XML parser that refuses a document type.

## Stats

`Stats` records in memory and writes new values at a hook event when the last writing is ten minutes old, and at shutdown, to [JSON-lines logs](../bin/README.md#state-on-disk). A series joins its name and dimensions with `|`:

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
- A Kotlin file sees the other files of its module as the classes the build last compiled, which hold no function bodies, no initializers of properties that are not constants and none of the annotations the compiler drops. Lint and type-resolution detekt are therefore given, as source, up to 24 of the module's Kotlin files that declare at the top level something the file names: first those an import names, then those of its own package and of packages it imports whole. Type-resolution detekt takes those first, then each unbuilt source set the file names something of that is Kotlin alone and fits in the rest whole, the files newer than classes taken from another variant or worktree, and the files its module's classes may be behind, and tries the file alone when it does not compile beside the others. Still read as classes: Java files, a declaration in a directory not named after its package, a member reached without naming anything its file declares at the top level, what those files use of further files, and files beyond the 24. The cache key of a result includes the contents of the files given.
- A Java class recompiled without rebuilding its jar is not noticed by kept compiler sessions.
- What a harness sends over the MCP bridge in the instant its worker is going away can be lost: the bridge's connection is still open and takes it. The bridge sends what comes after it has seen the connection end to the next worker.
- Restarting the worker drops Codex's MCP connection. An open Codex session has no hooks until restarted, and session-start guidance arrives with the first turn.

See [lint](../analyzer-lint/README.md#limits) and [detekt](../analyzer-detekt/README.md#limits) for what each leaves out, and [sync limits](../sync/README.md#limits) for unsupported wiring.
