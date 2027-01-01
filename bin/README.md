# Commands

`bin/entangle <command>` talks to the worker over its Unix socket. Commands that need the worker start it if necessary. File and directory arguments can use relative paths and contain spaces. The launcher rejects tabs and line breaks.

If the worker exits before answering, the command prints nothing on standard output, reports the exit in one line on standard error and exits with 1.

Hooks use `bin/entangle hook <harness>` and `bin/entangle-mcp`. Supply a harness name when calling a hook; without one, it returns an empty reply. If the worker cannot start or exits before answering, the hook prints `{}` and exits with 0. `bin/entangle-mcp` keeps one connection for the harness session. If `update` or another operation replaces the worker, it reconnects and loses only the request in progress.

| Command | What it does |
|---|---|
| `install [claude] [codex] [devin] [agy] [pi] [opencode]` | Builds entangler on first use and installs user-level hooks for the named harnesses, all by default |
| `uninstall` | Removes entangler's hooks, its MCP entry in Codex's config and the `~/.entangler` link. Preserves other settings and entangler's own state |
| `update` | In a git checkout, runs `git pull --ff-only`, then `build`, `start` and `reinstall`. A [distribution](#the-two-shapes-of-an-installation) reports that it must be replaced with a newer release. Both preserve jars in [`extensions/`](../extensions/README.md) |
| `reinstall` | Rewrites the installed hooks to match this build |
| `build` | In a source checkout, builds into `build/install/worker.next`, stops the worker, swaps distributions and restarts it if it was running. The previous build stays in `build/install/worker.next`. For a distribution, reports that there is nothing to build |
| `start` | Starts the worker if it is not running |
| `stop` | Asks for the worker's pid, requests shutdown, waits five seconds, then signals it and finally kills it if necessary |
| `ping` | Prints the worker's pid |
| `status` | Shows the process, HTTP port, mode, the commit used to build entangler (uncommitted changes do not count), the log, cache and runtime directories, MCP connections, jobs, how many directories are [watched for changes](../worker/README.md#watched-directories), the [extension jars](../extensions/README.md) the worker was started with, [retained and released memory](../worker/README.md#memory), the heap, the [sync route](../sync/README.md#through-the-tooling-api) and where it is set, while the route is `half` which way syncs go now and until when, the `-javaagent` argument that has a build's own Gradle daemons load the agent and, for each build synced, how it was synced last, how it will be synced next, in which daemon and why, each sync under way with how it is being done and for how long, synced builds, the analyzers each build resolved and build outputs. A build whose last sync failed, in any worktree of the repository, is shown with when it failed, the first line of what Gradle said and [when it is tried again](../sync/README.md#after-a-sync-that-failed). Warns when the worker's JDK differs from the repository's daemon toolchain |
| `where` | Prints the port, the [directories](#state-on-disk) and the socket, one `name value` a line, without starting the worker |
| `check <file or directory>...` | Runs every analyzer on the files as they are on disk and prints all findings, including ones that predate the session. For a directory, selects changed files under it that an analyzer covers, so `check .` at a checkout's root checks the whole change. When detekt with type resolution answers that the classes a file compiles against were changed too recently to be answered for, as straight after a build, `check` waits until they can be, two seconds at most, and analyzes the file once more. See [outcomes and exit values](#what-check-and-format-say-and-how-they-exit) |
| `format <file or directory>...` | Applies Spotless's fixes, or buf's where Spotless does not cover the file, and prints what it could not fix. For a directory, selects the same files as `check` but requires formatter coverage, so `format .` at a checkout's root formats the whole change. See [outcomes and exit values](#what-check-and-format-say-and-how-they-exit) |
| `classpath <file> [lint]` | Prints what the worker takes the file to compile against as the disk is now, as a sync read it from the file's compile task, or with `lint` as the lint model has it: its module, variant, lint model and compile task, then each boot, classpath and friend entry, each source directory and each source set that is not built. A file with no classpath gets the reason. A sync of the build that is under way is waited for, and none is asked for. A path that is not absolute is taken from the directory the command runs in |
| `sync [<path>]` | Syncs eligible Gradle builds in the checkout containing the path, defaulting to the current directory. See [sync](../sync/README.md) |
| `mode [on\|off]` | Shows or sets the mode |
| `route [off\|on\|half]` | Shows how a build that can sync [through the Tooling API](../sync/README.md#through-the-tooling-api) is synced and where that setting comes from, or saves it first |
| `report` | Summarizes the event log |
| `stats [hours]` | Prints the worker's stats for the last 24 hours, or the number given. See [stats](../worker/README.md#stats) |

## What check and format say and how they exit

`check` prints one line per analyzer with its outcome (`OK`, `DEGRADED`, `SKIPPED` or `FAILED`), whether the result was cached or how long it took, and any note, followed by the findings. An `OK` lint line names the issues lint could not check, because their checks list the module's files or ask for a lint model lint here does not have, with the Gradle task that checks them. It does not mention the other [excluded lint checks](../analyzer-lint/README.md#limits). The command checks each file once, even if you name it twice or also name a directory containing it.

For a file that does not compile, each compiler error appears as a finding under the analyzer that resolves types. The note lists only the first three errors. If a build may report different errors, the line ends with the reason:

```text
app/src/main/kotlin/app/Screen.kt
  detekt-tr  DEGRADED  41.2 ms   2 compiler errors, first at 12:9 Unresolved reference 'DaggerApp'.; 14:5 Return type mismatch: expected 'Int'. A build may not report these errors: the build may have code yet to generate.
    12:9 UNRESOLVED_REFERENCE: Unresolved reference 'DaggerApp'.
    14:5 RETURN_TYPE_MISMATCH: Return type mismatch: expected 'Int'.
```

The last line counts the files checked, findings printed, files not analyzed and compiler errors. The command exits with the corresponding value from the first applicable row:

| Exit | Last line | When |
|---|---|---|
| 1 | `entangler: check failed: 2 files, 0 findings, 0 files not analyzed, 1 path not checked. Next: name paths that exist in a checkout, then run it again.` | The path does not exist (`<path>: no such file`), is outside a git checkout with a Gradle wrapper, or cannot be read. For a directory, git cannot list all changes. The command also exits with 1 if the worker exits before answering; in that case it prints no summary line |
| 3 | `entangler: check found problems: 2 files, 3 findings, 0 files not analyzed` | An analyzer has a finding for a file |
| 4 | `entangler: check incomplete: 2 files, 0 findings, 1 file not analyzed, 5 compiler errors. Next: run :app:generateDebugAndroidTestLintModel with Gradle, then run it again.` | An analyzer covering the file returned `SKIPPED`, `DEGRADED` or `FAILED`, for example because of compiler errors or missing compiled classes. If the synced build model does not match the current checkout, the output includes a `not synced` line under the file |
| 0 | `entangler: check passed: 2 files, 0 findings, 0 files not analyzed` | Every analyzer covering a file returned `OK` without findings. Files with no analyzer coverage also pass, as do directories with no changed files covered by an analyzer |

Compiler errors are counted separately from findings.

If the last line reports `failed` or `incomplete`, it includes any next steps identified in the output.

| Next | From |
|---|---|
| `run <tasks> with Gradle` | Analyzer notes name tasks to generate a lint model, compile a source set or build a rules jar. The summary lists each task once, up to four tasks, followed by `and N more` |
| `run entangle sync` | An analyzer requests a new sync, or the synced build model still does not match the checkout after the check waits for sync |
| `let the build that is running end` | An analyzer that found a build rewriting the classes it read |
| `wait until the files it names are no longer being written` | An analyzer each of whose plans had a file it read written before the run |
| `see that git answers in the checkout` | An analyzer whose plan git gave no answer: it could not be started, did not end in time or failed |
| `name paths that exist in a checkout` | A path that does not exist, is outside every checkout or cannot be read |
| `name the files to check` | Git cannot list all changes in a directory |

If a path contains a tab or line break, the command exits with 2 before checking anything.

For a directory, the command selects changed files covered by an analyzer. Changes include committed changes since the branch diverged from `origin`'s default branch and uncommitted changes. Each analyzer determines its coverage from the synced build model, regardless of file type. Shell scripts and Markdown files covered by the build's Spotless configuration are checked and formatted alongside Kotlin.

- The command does not print or count changed files with no analyzer coverage. If no changed files have coverage, it prints `<directory>: the branch changes no file here that an analyzer covers`.
- `format` selects files the same way, using formatter coverage.
- If you name a file explicitly, the command always prints and counts it.
- The command never reads changed files under `build/`.
- The command reads changed files over 1,000,000 bytes only if the worker accepts that file type after a shell command (`.kt`, `.kts`, `.java`, `.proto`, `.toml`, `.gradle`, a source set's XML resources).
- If `refs/remotes/origin/HEAD` is not set, the command checks only uncommitted changes, reports that limitation and fails.
- The command also fails if the checkout contains more files in new directories than git lists.

The launcher reads the exit value from the last line. Older launchers and workers retain the previous behavior: they exit with 0 unless a path does not exist.

`format` waits for a sync of the file's build that is due or under way before it formats the file, as `check` does, so both answer from the same build model: a formatter that covers the file in the build as it is now formats it, and the build has no formatter for a file only when the synced build says so. Before, `format` answered from the model before the sync it had asked for, and said that no formatter covers a file `check` then showed Spotless to cover.

`format` prints one line per file: `formatted`, `already formatted`, what formatting cannot correct, why formatting failed, or that the build has no formatter for it. It preserves fixes from successful Spotless steps if another step reports a lint finding it cannot fix. A failed format produces no rewrite. If the file changes during formatting, the command leaves it alone and asks you to run it again. Its last line and exit value follow the same order:

| Exit | Last line | When |
|---|---|---|
| 1 | `entangler: format failed: 2 files, 1 rewritten, 0 with problems left, 0 not formatted, 1 path not reached` | The path is outside a git checkout with a Gradle wrapper, cannot be read (including because it does not exist), or names a directory for which git cannot list all changes. The command also exits with 1 if the worker exits |
| 3 | `entangler: format found problems: 2 files, 2 rewritten, 1 with problems left, 0 not formatted` | A file has a problem formatting cannot correct |
| 4 | `entangler: format incomplete: 2 files, 1 rewritten, 0 with problems left, 1 not formatted` | A formatter covering the file could not format it, or the file changed during formatting |
| 0 | `entangler: format passed: 2 files, 1 rewritten, 0 with problems left, 0 not formatted` | Every file covered by a formatter now matches its required format. Files with no formatter coverage also pass |

## Mode and report

| Mode | Effect |
|---|---|
| `on`, the default | Hooks analyze, report findings, write the event log and hold a stop once when findings remain |
| `off` | Hooks do nothing: no analysis, no messages to the agent, no event log, no update notices |

The worker saves mode and `route` changes in the [settings directory](#state-on-disk) and applies them without a restart.

`report` summarizes `events.jsonl` in the [log directory](#state-on-disk):

- Events and sessions, and how long each hook took inside the worker, by harness.
- How long each analyzer took, how often its result was cached, and its outcomes.
- Failed analyses by analyzer and error, with the time and file of each error's most recent occurrence.
- Findings reported, by analyzer and rule, and findings withheld.
- How often agents requested Gradle tasks that repeat the analyzers, and how many sessions did so.
- Stops that were held, and whether the findings were fixed by the end of the turn.

Only the current log is read. Events do not distinguish agent edits from human edits or compare against build results.

## Settings

The worker reads these environment variables at startup:

| Variable | Default | Meaning |
|---|---|---|
| `ENTANGLER_SESSIONS` | 12 | Compiler sessions cached per type-aware analyzer |
| `ENTANGLER_SESSION_IDLE_MINUTES` | 30 | How long an unused compiler session is kept |
| `ENTANGLER_AGENT_IDLE_MINUTES` | 20 | How long after its last event an agent session keeps its files' contents and analyses in memory and its compiler sessions alive |
| `ENTANGLER_AGENT_SESSIONS` | 8 | Maximum number of agent sessions retaining compiler sessions. A new session replaces the session with the oldest analysis request |
| `ENTANGLER_WARM_UP_RUNS` | 150 | Background repeats of an analyzer's first complete Kotlin run; 0 turns warm-up off |
| `ENTANGLER_EDIT_WAIT_MS` | 400 | How long the reply after an edit waits for analysis |
| `ENTANGLER_STOP_WAIT_MS` | 20000 | How long a stop waits for analysis |
| `ENTANGLER_TASK_WAIT_MS` | 15000 | How long the note about Gradle tasks waits for analysis |
| `ENTANGLER_INCREMENTAL_SYNC` | The route saved by `bin/entangle route`, else off | `on`, `true`, `yes` or `1` has a build with Isolated Projects active, on a Gradle version the Java agent lists, [synced through the Tooling API](../sync/README.md#through-the-tooling-api). `half` [alternates at random](../sync/README.md#comparing-the-two-routes) between that and the task. `off`, `false`, `no` or `0` keeps every sync on the task. Any other value is ignored. While the variable names a route, it overrides the saved one. `on` and `half` cost a second Gradle daemon's memory for each such build unless the build's own daemons load the agent. `bin/entangle status` prints the argument to add to `org.gradle.jvmargs` for that |
| `ENTANGLER_SYNC_QUIET_MILLIS` | 2000 | How long the build files a sync reads must have gone unwritten before a sync asked for in the background begins. A check or a stop that waits on the sync starts it at once, and it waits five times this at most. Also how often the worker looks at those files while a sync runs, to stop a sync whose result it could not store. 0 starts every sync at once and looks at nothing while one runs |
| `ENTANGLER_SYNC_DAEMON_IDLE_MINUTES` | 30 | How long a Gradle daemon the worker started for those syncs may go without one before it ends and gives its memory back |
| `ENTANGLER_SYNC_DAEMON` | shared | `own` has each checkout's Tooling API syncs run in [a Gradle daemon kept for that checkout](../sync/README.md#through-the-tooling-api), at the cost of that daemon's memory |
| `ENTANGLER_SYNC_DAEMON_HEAP` | The build's own | The largest heap of a daemon the worker starts for syncs, as `-Xmx` takes it in megabytes or gigabytes, such as `6g`, and no less than 300 MB. The worker then also sets a small initial heap, since the build's own arguments may name an initial heap above that limit |
| `ENTANGLER_IDLE_MINUTES` | 120 | The worker exits after this long with no hook events and no MCP connection |
| `ENTANGLER_JAVA` | See below | The `java` executable used to run the worker |
| `JAVA_OPTS`, `ENTANGLER_OPTS` | Empty | JVM options, applied in that order after the defaults below and after the kept ones |

For example, to give the worker a larger heap:

```sh
bin/entangle stop
ENTANGLER_OPTS="-Xms6g -Xmx6g" bin/entangle start
```

An agent's hook starts the worker when it is not running, with that agent's environment, so options given in the environment last only until the worker next starts some other way. Options written to `jvm-options` in the settings directory that `bin/entangle where` prints, one or more to a line, are applied after the defaults whoever starts the worker:

```sh
echo "-Xms6g -Xmx6g -XX:MaxMetaspaceSize=3g" >"$(bin/entangle where | sed -n 's/^config //p')/jvm-options"
```

The launcher reads these variables on every run. Set them in the environment for hooks and commands as well as for worker startup:

| Variable | Default | Meaning |
|---|---|---|
| `ENTANGLER_PORT` | 47912 | The loopback HTTP port. The installation's [directories](#state-on-disk) also use this port number. Hooks installed for one port post to that port |
| `ENTANGLER_LOGS`, `ENTANGLER_CACHE`, `ENTANGLER_RUNTIME`, `ENTANGLER_CONFIG` | See [State on disk](#state-on-disk) | An exact directory path to override the platform default |

## How the worker is started

The launcher uses the first available Java installation in this order:

1. The `java` executable specified by `ENTANGLER_JAVA`.
2. The build's Java toolchain, JDK 27. Gradle downloads it if it is missing, and `build` records its location in the installation's `java-home`.
3. The first of JDK 27, 25 and 21 that `/usr/libexec/java_home` finds.
4. `java` on `PATH`.

- To build entangler, you need a JDK (17 or later) to run Gradle.
- A distribution has no `java-home`. On Linux it uses `java` on `PATH` unless you set `ENTANGLER_JAVA` to another executable.
- The launcher connects to the worker with `nc -U`. Use a version of `nc` that supports `-U` (OpenBSD netcat or ncat). The launcher reports an error if it does not.
- If none of `LC_ALL`, `LC_CTYPE` or `LANG` specifies a UTF-8 locale, the launcher starts the worker with `LC_ALL=C.UTF-8`.

| Default JVM option | Why |
|---|---|
| `-Xms4g -Xmx4g` | Fixed 4 GB heap; eight agent sessions' compiler state holds up to about 2.4 GB |
| `-XX:MaxMetaspaceSize=1g` | Bounds the analyzers' class metadata |
| `-XX:G1IHOP=70` on JDK 27, `-XX:InitiatingHeapOccupancyPercent=70` before it, with `-XX:-G1UseAdaptiveIHOP` | Fixes the threshold at which G1 starts marking |
| `-Djava.util.concurrent.ForkJoinPool.common.parallelism=2` | Limits compiler cache maintenance to two threads |
| `-XX:+ExitOnOutOfMemoryError` | A worker that runs out of memory exits, and the next session start or prompt starts a new one |
| `-Djava.awt.headless=true` | No UI |
| `--sun-misc-unsafe-memory-access=allow --enable-native-access=ALL-UNNAMED` on JDK 24 and later | The analyzers' dependencies use unsafe and native access |
| `--enable-final-field-mutation=ALL-UNNAMED` on JDK 26 and later | The analyzers' dependencies set final fields by reflection |

When class metadata passes four fifths of `MaxMetaspaceSize`, the worker closes the compiler sessions nothing is using and writes a line to `worker.log` with what it kept. A later request builds what it needs again. The worker does so again only once the JVM has unloaded classes since, because until then the figure does not show what closing them came to.

- It closes a tool class loader only when no request is using it and none has asked for it since the worker last released class metadata, so the first release closes none. A loader that requests keep asking for would be made again at once, and its classes, about 75 MB of metadata for detekt's or lint's, loaded a second time before the JVM unloads the first.
- Closed sessions free next to no class metadata. When every loader has been asked for, nothing here can release more: the line says so once, and no further line is written until a release closes a loader or class metadata falls back within four fifths.

When what the heap held after it was last collected passes four fifths of `-Xmx`, the worker closes the compiler sessions nothing is using as well, and writes a line to `worker.log` with what it kept. What a session keeps in the heap goes with it: its compiler's state, and the parsed files of a detekt task that the last request of each detekt setup was read beside, about 28 times their source in memory. The worker does so again after each collection that leaves the heap that full, and writes no further line until the heap has held less. The figure is what the JVM says each part of the heap held after the latest collection by a collector that manages the part. A young collection tells what the old generation held after it, so the figure follows what is promoted there, and it counts what is no longer used there until marking, which starts at 70%, has found it. Between two collections the figure does not move, so a request that keeps more than about a tenth of the heap by itself can still run the worker out.

The launcher does not select a garbage collector or schedule timed collections.

The launcher starts the worker with `GIT_OPTIONAL_LOCKS=0`. Both launchers run on `/bin/dash`.

## The two shapes of an installation

The launcher and worker identify the installation type from the contents beside the launcher's directory.

| Shape | Layout | Built and updated |
|---|---|---|
| Distribution | `bin/entangle`, `bin/entangle-mcp`, `lib/*.jar`, `tools/`, `sync/`, `extensions/` | Unpacked from the archive that `./gradlew :worker:distTar` or `:worker:distZip` writes to `worker/build/distributions`. No source and no Gradle build of entangler |
| Source checkout | `bin/entangle` at the repository's root, the same distribution under `build/install/worker` | `bin/entangle build`, `bin/entangle update` |

In a source checkout, `var/port` supplies the port unless `ENTANGLER_PORT` is set. Distributions ignore `var/port`. The regression commands keep fixture checkouts under the source installation's `var/regression`; see [regression](../regression/README.md).

## State on disk

Default directories are scoped by port. Directory overrides use the supplied path unchanged. A worker cleans only its own port's directories. To remove state for an unused port, delete its `<port>` directories beside the active ones.

| What | macOS | Linux and others |
|---|---|---|
| Logs and stats | `~/Library/Logs/entangler/<port>/` | `${XDG_STATE_HOME:-~/.local/state}/entangler/<port>/` |
| Cache | `~/Library/Caches/entangler/<port>/` | `${XDG_CACHE_HOME:-~/.cache}/entangler/<port>/` |
| Settings | `~/Library/Application Support/entangler/<port>/` | `${XDG_CONFIG_HOME:-~/.config}/entangler/<port>/` |
| Runtime | `$XDG_RUNTIME_DIR/entangler/<port>/` if set, otherwise `${TMPDIR:-/tmp}/entangler-<uid>/<port>/` | Same |

The launcher creates the runtime directory with access restricted to the current user. A Unix socket's path is limited to 103 bytes. When the temporary directory makes the path longer, the runtime directory is `/tmp/entangler-<uid>/<port>/` instead. The launcher rejects an `ENTANGLER_RUNTIME` directory if it would exceed that limit.

| Directory | File | What it holds |
|---|---|---|
| Logs | `events.jsonl`, `events.1.jsonl` | The current and previous event logs. The log rotates at 64 MB |
| Logs | `stats.jsonl`, `stats.1.jsonl` | The [stats](../worker/README.md#stats) and the previous log. Rotation is at 64 MB |
| Logs | `syncs.jsonl`, `syncs.1.jsonl` | [One line per sync](../sync/README.md#the-sync-log) and the previous log. Rotation is at 64 MB. A line that cannot be written is dropped, and the next that can be is preceded by one that says how many were |
| Logs | `worker.log` | Starts, errors and syncs. A line that cannot be written is dropped, and the next that can be says how many were, since when and why the first was |
| Logs | `worker.out`, `worker.1.out` | Output of the JVM and the analyzers. At worker startup, output over 8 MB replaces the previous output log |
| Logs | `sync.log` | Appended Gradle output from syncs |
| Cache | `sync/` | [Synced models](../sync/README.md#which-model-a-worktree-uses), in a directory for each repository. When reading models, the worker records the repository's main checkout path in `.checkout` in that directory, at most once a day. When cleaning `tmp/`, the worker deletes model directories if their checkout no longer exists or they have had no writes for 14 days |
| Cache | `asked/` | For each build synced through the Tooling API, how often Gradle's cache for it was found suspect, a marker while a request is under way, and in `facts/` what its last task sync reported of Gradle, Isolated Projects and the agent |
| Cache | `lint/` | Lint's own cache |
| Cache | `update.json` | The latest update-check result |
| Cache | `tmp/` | Baseline slices, one-file lint projects, sync scratch, copies of jars built in the repository and profiler recordings. The worker clears the first three at startup. At startup and when closing idle compiler sessions, at most once an hour, it deletes the jar copies that none of its analyses asked for within a day and other entries with no writes for a day |
| Settings | `mode` | The saved mode, if set |
| Settings | `route` | The sync route saved by `bin/entangle route`, if set |
| Settings | `route-seed` | The number that the `half` route [draws each half hour's route](../sync/README.md#comparing-the-two-routes) from. The worker writes it at the first draw. Deleting it changes the draws |
| Settings | `gradle-agent.jar` | The [Java agent](../gradle-agent/README.md), copied from the installation when the worker starts and the copy is missing or differs. Remove the `-javaagent` argument from `org.gradle.jvmargs` before deleting it: a JVM that is named a missing agent jar does not start |
| Runtime | `worker.sock`, `worker.lock`, `given`, `stamp`, `commands/` | The Unix socket, the single-worker lock, and harness-specific hook environment variables. The worker writes the variables at startup; the launcher reads them to suppress replies to hooks run by another harness. `stamp` is the file the worker writes to read the file system's clock, and `commands/` holds the output of each command the worker runs while it runs |

To remove an installation, run `uninstall` and `stop`, then delete the four directories that `where` prints and the installation itself.

`install` also writes:

| Path | What it holds |
|---|---|
| `~/.entangler` | A link to the installation, so hook definitions use the same path on every machine |
| `settings.json` in `~/.claude` and every `~/.claude-*` | Command hooks for session start and prompt, HTTP hooks for tool use, stop and subagent stop |
| `hooks.json` in `~/.codex` and every `~/.codex-*` | A command hook for session start and `mcp_tool` hooks for the rest |
| `config.toml` in the same Codex directories | The `entangler` MCP server, between `# >>> entangler` and `# <<< entangler` |
| `config.json` in `~/.config/devin` | Command hooks for session start, prompt, tool use and stop |
| `hooks.json` in `~/.gemini/config` | The set of command hooks named `entangler`, for Antigravity's session start, first model call, tool use and stop |
| `extensions/entangler.ts` in `~/.pi/agent` | The pi extension that runs the launcher at session start, prompt, tool use and the end of a run. Preserves existing files that entangler did not write |
| `plugins/entangler.ts` in `~/.config/opencode` | The OpenCode plugin that runs the launcher at a prompt, tool use and when a session or subagent goes idle. Preserves existing files that entangler did not write |

Other settings are preserved; JSON settings may be reformatted.
