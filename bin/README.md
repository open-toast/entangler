# Commands

`bin/entangle <command>` talks to the worker over its Unix socket. Commands that need the worker start it if necessary. File and directory arguments can be relative and contain spaces; tabs and line breaks are refused.

A command whose worker goes away before it has answered prints nothing on standard output, says so in one line on standard error and exits with 1. An unfinished answer is not printed.

Hooks use `bin/entangle hook <harness>` and `bin/entangle-mcp`. A hook needs a harness name; omitting it gets an empty reply. A hook whose worker cannot be started, or goes away before it has answered, prints `{}` and exits with 0. `bin/entangle-mcp` keeps one connection for a harness's whole session: when the worker is replaced under it, as by `update`, it connects to the next one, and the request that was under way is the only one lost.

| Command | What it does |
|---|---|
| `install [claude] [codex] [devin] [agy] [pi] [opencode]` | Builds entangler on first use and installs user-level hooks for the named harnesses, all by default |
| `uninstall` | Removes entangler's hooks, its MCP entry in Codex's config and the `~/.entangler` link. Other settings and entangler's own state stay |
| `update` | In a git checkout, runs `git pull --ff-only`, then `build`, `start` and `reinstall`. A [distribution](#the-two-shapes-of-an-installation) says that it is updated by installing a newer release in its place. Neither removes jars from [`extensions/`](../extensions/README.md) |
| `reinstall` | Rewrites the installed hooks to match this build |
| `build` | In a source checkout, builds into `build/install/worker.next`, stops the worker, swaps distributions and restarts it if it was running. The previous build stays in `build/install/worker.next`. A distribution has nothing to build and says so |
| `start` | Starts the worker if it is not running |
| `stop` | Asks for the worker's pid, requests shutdown, waits five seconds, then signals it and finally kills it if necessary |
| `ping` | Prints the worker's pid |
| `status` | Process, HTTP port, mode, the commit the build was made from (uncommitted changes do not count), the log, cache and runtime directories, MCP connections, jobs, how many directories are [watched for changes](../worker/README.md#watched-directories), the [extension jars](../extensions/README.md) the worker was started with, what is [kept in memory and what was released](../worker/README.md#memory), the heap, synced builds, the analyzers each build resolved and build outputs. Warns when the worker's JDK differs from the repository's daemon toolchain |
| `where` | Prints the port, the [directories](#state-on-disk) and the socket, one `name value` a line, without starting the worker |
| `check <file or directory>...` | Runs every analyzer on the files as they are on disk and prints all findings, including ones that predate the session. A directory stands for the files under it that the branch changes and an analyzer covers, so `check .` at a checkout's root checks the whole change. The last line says how the check ended, and [the exit value](#what-check-and-format-say-and-how-they-exit) says the same |
| `format <file or directory>...` | Applies Spotless's fixes, or buf's where Spotless does not cover the file, and prints what it could not fix. A directory stands for the same files as it does for `check`, with a formatter in place of an analyzer, so `format .` at a checkout's root formats the whole change. The last line says how it ended, and [the exit value](#what-check-and-format-say-and-how-they-exit) says the same |
| `sync [<path>]` | Syncs eligible Gradle builds in the checkout containing the path, defaulting to the current directory. See [sync](../sync/README.md) |
| `mode [on\|off]` | Shows or sets the mode |
| `report` | Summarizes the event log |
| `stats [hours]` | Prints the worker's stats for the last 24 hours, or the number given. See [stats](../worker/README.md#stats) |

## What check and format say and how they exit

`check` prints one line per analyzer with its outcome (`OK`, `DEGRADED`, `SKIPPED` or `FAILED`), whether the result was cached or how long it took, and any note, followed by the findings. Lint checks [left out](../analyzer-lint/README.md#limits) of a run add no note to an `OK` lint line. A file named twice, or named and under a directory that is named, is checked once.

A file that does not compile has every compiler error under the line of the analyzer that resolves types, in the form of a finding, where the note names only the first three. When a build may not report them as they are here, the line ends with why:

```text
app/src/main/kotlin/app/Screen.kt
  detekt-tr  DEGRADED  41.2 ms   2 compiler errors, first at 12:9 Unresolved reference 'DaggerApp'.; 14:5 Return type mismatch: expected 'Int'. A build may not report these errors: the build may have code yet to generate.
    12:9 UNRESOLVED_REFERENCE: Unresolved reference 'DaggerApp'.
    14:5 RETURN_TYPE_MISMATCH: Return type mismatch: expected 'Int'.
```

The last line counts the files checked, every finding printed, the files not analyzed and the compiler errors, and the command exits with the value the line stands for. The first row that applies decides:

| Exit | Last line | When |
|---|---|---|
| 1 | `entangler: check failed: 2 files, 0 findings, 0 files not analyzed, 1 path not checked. Next: name paths that exist in a checkout, then run it again.` | A path could not be checked: it does not exist (`<path>: no such file`), is in no git checkout with a Gradle wrapper or cannot be read, or it is a directory whose changes git cannot list in full. Also when the worker goes away before it answers, which prints no such line |
| 3 | `entangler: check found problems: 2 files, 3 findings, 0 files not analyzed` | An analyzer has a finding for a file |
| 4 | `entangler: check incomplete: 2 files, 0 findings, 1 file not analyzed, 5 compiler errors. Next: run :app:generateDebugAndroidTestLintModel with Gradle, then run it again.` | A file was not analyzed: an analyzer that covers it answered `SKIPPED`, `DEGRADED` or `FAILED`, as when it has compiler errors or classes it needs are not built here, or its build is not synced as the checkout is now, which adds a `not synced` line under the file |
| 0 | `entangler: check passed: 2 files, 0 findings, 0 files not analyzed` | Every analyzer that covers a file answered `OK` and none has a finding. A file no analyzer covers has nothing to fail, and neither has a directory the branch changes no such file under |

A file with compiler errors is not analyzed, since the rules did not run on it, and its errors are counted beside the findings, not among them.

A last line that says `failed` or `incomplete` ends with what to do before the command is run again, as far as what was printed says, so that it is enough to read the last line. Nothing is added when no line names a step.

| Next | From |
|---|---|
| `run <tasks> with Gradle` | The Gradle tasks the analyzers' notes name, each once, the first four and then `and N more`: the task that writes a lint model, compiles a source set or builds a jar of rules |
| `run entangle sync` | An analyzer whose note says the build is to be synced again, and a build that is still not synced as the checkout is once the check has waited for its sync |
| `let the build that is running end` | An analyzer that found a build rewriting the classes it read |
| `name paths that exist in a checkout` | A path that does not exist, is outside every checkout or cannot be read |
| `name the files to check` | A directory whose changes git cannot list in full |

A path with a tab or a line break in it exits with 2 before anything is checked.

A directory's files are the ones the branch changes since it left `origin`'s default branch, with what is uncommitted, that an analyzer covers. Each analyzer says so itself from what the sync read of the build, whatever kind of file it is: a shell script or a Markdown file that the build's Spotless formats is checked and formatted with the Kotlin. A changed file no analyzer covers is not printed and not counted, and a directory with none says `<directory>: the branch changes no file here that an analyzer covers`. For `format` the same goes with a formatter. A file that is named is always printed and counted. Two limits: a changed file under `build/` is never read, and one over 1,000,000 bytes is read only when it is of a kind the worker takes in after a shell command (`.kt`, `.kts`, `.java`, `.proto`, `.toml`, `.gradle`, a source set's XML resources). Where git names no such branch (`refs/remotes/origin/HEAD` is not set), only the uncommitted changes are checked, a line says so, and the check fails. It also fails where the checkout has more files in new directories than git lists.

The launcher reads the exit value from the last line. A launcher from before this, or a worker from before it, exits with 0 unless a path does not exist, as both did.

`format` prints one line per file: `formatted`, `already formatted`, what formatting cannot correct, why a formatter could not work on it, or that no formatter of the build covers it. It keeps successful Spotless steps' fixes when another step reports an uncorrectable lint. A failed format produces no rewrite. If the file changed during formatting, it is left alone and the command asks you to run it again. Its last line and exit value follow the same order:

| Exit | Last line | When |
|---|---|---|
| 1 | `entangler: format failed: 2 files, 1 rewritten, 0 with problems left, 0 not formatted, 1 path not reached` | A path could not be formatted: it is in no git checkout with a Gradle wrapper or cannot be read, which a path that does not exist cannot be, or it is a directory whose changes git cannot list in full. Also when the worker goes away |
| 3 | `entangler: format found problems: 2 files, 2 rewritten, 1 with problems left, 0 not formatted` | A file holds something formatting cannot correct |
| 4 | `entangler: format incomplete: 2 files, 1 rewritten, 0 with problems left, 1 not formatted` | A formatter that covers a file could not work on it, or the file changed while it was being formatted |
| 0 | `entangler: format passed: 2 files, 1 rewritten, 0 with problems left, 0 not formatted` | Every file a formatter covers is now as the formatter leaves it. A file no formatter covers has nothing to fail |

## Mode and report

| Mode | Effect |
|---|---|
| `on`, the default | Hooks analyze, report findings, write the event log and hold a stop once when findings remain |
| `off` | Hooks do nothing: no analysis, no messages to the agent, no event log, no update notices |

Setting the mode persists it in the [settings directory](#state-on-disk) and takes effect without a restart.

`report` summarizes `events.jsonl` in the [log directory](#state-on-disk):

- Events and sessions, and how long each hook took inside the worker, by harness.
- How long each analyzer took, how often its result was cached, and its outcomes.
- Analyses that failed, by analyzer and error, with when and in which file each last happened.
- Findings reported, by analyzer and rule, and findings withheld.
- How often agents asked Gradle for tasks that repeat the analyzers, and in how many sessions.
- Stops that were held, and whether the findings were fixed by the end of the turn.

Only the current log is read. Events do not distinguish agent edits from human edits or compare against build results.

## Settings

The worker reads these environment variables at startup:

| Variable | Default | Meaning |
|---|---|---|
| `ENTANGLER_SESSIONS` | 12 | Compiler sessions cached per type-aware analyzer |
| `ENTANGLER_SESSION_IDLE_MINUTES` | 30 | How long an unused compiler session is kept |
| `ENTANGLER_AGENT_IDLE_MINUTES` | 20 | How long after its last event an agent session keeps its files' contents and analyses in memory and its compiler sessions alive |
| `ENTANGLER_AGENT_SESSIONS` | 8 | How many agent sessions hold compiler sessions at once. One more takes the place of the one that asked for an analysis longest ago |
| `ENTANGLER_WARM_UP_RUNS` | 150 | Background repeats of an analyzer's first complete Kotlin run; 0 turns warm-up off |
| `ENTANGLER_EDIT_WAIT_MS` | 400 | How long the reply after an edit waits for analysis |
| `ENTANGLER_STOP_WAIT_MS` | 20000 | How long a stop waits for analysis |
| `ENTANGLER_TASK_WAIT_MS` | 15000 | How long the note about Gradle tasks waits for analysis |
| `ENTANGLER_IDLE_MINUTES` | 120 | The worker exits after this long with no hook events and no MCP connection |
| `ENTANGLER_JAVA` | See below | The `java` executable to run the worker on |
| `JAVA_OPTS`, `ENTANGLER_OPTS` | Empty | JVM options, applied in that order after the defaults below |

For example, to give the worker a larger heap:

```sh
bin/entangle stop
ENTANGLER_OPTS="-Xms6g -Xmx6g" bin/entangle start
```

The launcher reads these on every run, so set them wherever hooks and commands run, not only where the worker is started:

| Variable | Default | Meaning |
|---|---|---|
| `ENTANGLER_PORT` | 47912 | The loopback HTTP port, which also names the installation's [directories](#state-on-disk). Hooks installed for one port post to that port |
| `ENTANGLER_LOGS`, `ENTANGLER_CACHE`, `ENTANGLER_RUNTIME`, `ENTANGLER_CONFIG` | See [State on disk](#state-on-disk) | A directory to use as it is, in place of the platform's |

## How the worker is started

The worker runs on the first of these that is there:

1. The `java` that `ENTANGLER_JAVA` names.
2. The JDK the build ran on, which `build` records in the installation's `java-home`. It is the build's Java toolchain, JDK 27, which Gradle downloads when the machine has none.
3. The first of JDK 27, 25 and 21 that `/usr/libexec/java_home` finds.
4. `java` on `PATH`.

Building entangler needs only a Java that Gradle itself starts on. A distribution has no `java-home`, so on Linux it runs on `java` on `PATH` unless `ENTANGLER_JAVA` names another. The launcher reaches the worker with `nc -U`, so `nc` must be a netcat with `-U` (OpenBSD netcat or ncat), and says so when it is not. A worker started with no UTF-8 locale in `LC_ALL`, `LC_CTYPE` or `LANG` gets `LC_ALL=C.UTF-8`.

| Default JVM option | Why |
|---|---|
| `-Xms4g -Xmx4g` | Fixed 4 GB heap; eight agent sessions' compiler state holds up to about 2.4 GB |
| `-XX:MaxMetaspaceSize=1g` | Bounds the analyzers' class metadata |
| `-XX:G1IHOP=70` on JDK 27, `-XX:InitiatingHeapOccupancyPercent=70` before it, with `-XX:-G1UseAdaptiveIHOP` | Fixes the threshold at which G1 starts marking |
| `-Djava.util.concurrent.ForkJoinPool.common.parallelism=2` | Keeps the compiler caches' upkeep to two threads |
| `-XX:+ExitOnOutOfMemoryError` | A worker that runs out of memory exits, and the next session start or prompt starts a new one |
| `-Djava.awt.headless=true` | No UI |
| `--sun-misc-unsafe-memory-access=allow --enable-native-access=ALL-UNNAMED` on JDK 24 and later | The analyzers' dependencies use unsafe and native access |
| `--enable-final-field-mutation=ALL-UNNAMED` on JDK 26 and later | The analyzers' dependencies set final fields by reflection |

The launcher selects no collector and schedules no timed collections.

The launcher starts the worker with `GIT_OPTIONAL_LOCKS=0`. Both launchers run on `/bin/dash`.

## The two shapes of an installation

The launcher and the worker tell the two apart by what is beside the launcher's directory.

| Shape | Layout | Built and updated |
|---|---|---|
| Distribution | `bin/entangle`, `bin/entangle-mcp`, `lib/*.jar`, `tools/`, `sync/`, `extensions/` | Unpacked from the archive that `./gradlew :worker:distTar` or `:worker:distZip` writes to `worker/build/distributions`. No source and no Gradle build of entangler |
| Source checkout | `bin/entangle` at the repository's root, the same distribution under `build/install/worker` | `bin/entangle build`, `bin/entangle update` |

In a source checkout, `var/port` supplies the port unless `ENTANGLER_PORT` is set. Distributions ignore `var/port`. The regression commands keep fixture checkouts under the source installation's `var/regression`; see [regression](../regression/README.md).

## State on disk

Default directories are scoped by port. Directory overrides use the supplied path unchanged. A worker cleans only its own port's directories. Those of a port no worker runs on any more stay until they are removed by hand: they are the `<port>` directories beside the ones in use.

| What | macOS | Linux and others |
|---|---|---|
| Logs and stats | `~/Library/Logs/entangler/<port>/` | `${XDG_STATE_HOME:-~/.local/state}/entangler/<port>/` |
| Cache | `~/Library/Caches/entangler/<port>/` | `${XDG_CACHE_HOME:-~/.cache}/entangler/<port>/` |
| Settings | `~/Library/Application Support/entangler/<port>/` | `${XDG_CONFIG_HOME:-~/.config}/entangler/<port>/` |
| Runtime | `$XDG_RUNTIME_DIR/entangler/<port>/` if set, otherwise `${TMPDIR:-/tmp}/entangler-<uid>/<port>/` | Same |

The runtime directory is created for the person alone. A Unix socket's path is limited to 103 bytes. When the temporary directory makes the path longer, the runtime directory is `/tmp/entangler-<uid>/<port>/` instead. A directory named in `ENTANGLER_RUNTIME` that makes the path longer is refused.

| Directory | File | What it holds |
|---|---|---|
| Logs | `events.jsonl`, `events.1.jsonl` | The event log and the one before it. It rotates at 64 MB |
| Logs | `stats.jsonl`, `stats.1.jsonl` | The [stats](../worker/README.md#stats) and the previous log. Rotation is at 64 MB |
| Logs | `worker.log` | Starts, errors and syncs |
| Logs | `worker.out`, `worker.1.out` | Output of the JVM and the analyzers. When a worker is started and it is over 8 MB, it is moved aside in place of the one before it |
| Logs | `sync.log` | Appended Gradle output from syncs |
| Cache | `sync/` | [Synced models](../sync/README.md#which-model-a-worktree-uses), in a directory for each repository. A worker writes the path of the repository's main checkout to `.checkout` there when it reads the models, at most once a day. A directory whose checkout is gone, or that nothing has written to for 14 days, is deleted when `tmp/` is swept |
| Cache | `lint/` | Lint's own cache |
| Cache | `update.json` | The last answer about a newer version |
| Cache | `tmp/` | Baseline slices, one-file lint projects, sync scratch and profiler recordings. The first two are cleared at start. Anything else that nothing has written to for a day is deleted, at start and when the worker closes idle compiler sessions, at most once an hour |
| Settings | `mode` | The mode, once someone sets it |
| Runtime | `worker.sock`, `worker.lock`, `given` | The Unix socket, the lock that allows one worker, and the variables each harness gives the hooks it runs, which the worker writes at start and the launcher reads to say nothing for a hook another harness runs |

To remove an installation, run `uninstall` and `stop`, then delete the four directories that `where` prints and the installation itself.

`install` also writes:

| Path | What it holds |
|---|---|
| `~/.entangler` | A link to the installation, so hook definitions read the same on every machine |
| `settings.json` in `~/.claude` and every `~/.claude-*` | Command hooks for session start and prompt, HTTP hooks for tool use, stop and subagent stop |
| `hooks.json` in `~/.codex` and every `~/.codex-*` | A command hook for session start and `mcp_tool` hooks for the rest |
| `config.toml` in the same Codex directories | The `entangler` MCP server, between `# >>> entangler` and `# <<< entangler` |
| `config.json` in `~/.config/devin` | Command hooks for session start, prompt, tool use and stop |
| `hooks.json` in `~/.gemini/config` | The set of command hooks named `entangler`, for Antigravity's session start, first model call, tool use and stop |
| `extensions/entangler.ts` in `~/.pi/agent` | The pi extension that runs the launcher at session start, prompt, tool use and the end of a run. A file there that entangler did not write is left alone |
| `plugins/entangler.ts` in `~/.config/opencode` | The OpenCode plugin that runs the launcher at a prompt, tool use and when a session or subagent goes idle. A file there that entangler did not write is left alone |

Other settings are preserved; JSON settings may be reformatted.
