# Commands

`bin/entangle <command>` talks to the worker over its Unix socket. Commands that need the worker start it if necessary. File and directory arguments can be relative and contain spaces; tabs and line breaks are refused.

Hooks use `bin/entangle hook <harness>` and `bin/entangle-mcp`. A hook needs a harness name; omitting it gets an empty reply.

| Command | What it does |
|---|---|
| `install [claude] [codex]` | Builds entangler on first use and installs user-level hooks for the named harnesses, both by default |
| `uninstall` | Removes entangler's hooks, its MCP entry in Codex's config and the `~/.entangler` link. Other settings and entangler's own state stay |
| `update` | In a git checkout, runs `git pull --ff-only`, then `build`, `start` and `reinstall`. A [distribution](#the-two-shapes-of-an-installation) says that it is updated by installing a newer release in its place |
| `reinstall` | Rewrites the installed hooks to match this build |
| `build` | In a source checkout, builds into `build/install/worker.next`, stops the worker, swaps distributions and restarts it if it was running. The previous build stays in `build/install/worker.next`. A distribution has nothing to build and says so |
| `start` | Starts the worker if it is not running |
| `stop` | Asks for the worker's pid, requests shutdown, waits five seconds, then signals it and finally kills it if necessary |
| `ping` | Prints the worker's pid |
| `status` | Process, HTTP port, mode, the commit the build was made from (uncommitted changes do not count), the log, cache and runtime directories, MCP connections, jobs, what is [kept in memory and what was released](../worker/README.md#memory), the heap, synced builds, the analyzers each build resolved and build outputs. Warns when the worker's JDK differs from the repository's daemon toolchain |
| `where` | Prints the port, the [directories](#state-on-disk) and the socket, one `name value` a line, without starting the worker |
| `check <file or directory>...` | Runs every analyzer on the files as they are on disk and prints all findings, including ones that predate the session. A directory stands for the source files under it that the branch changes |
| `format <file>...` | Applies Spotless's fixes, or buf's where Spotless does not cover the file, and prints what it could not fix |
| `sync [<path>]` | Syncs every Gradle build in the checkout, by default the one in the current directory. See [sync](../sync/README.md) |
| `mode [on\|off]` | Shows or sets the mode |
| `report` | Summarizes the event log |
| `stats [hours]` | Prints the worker's stats for the last 24 hours, or the number given. See [stats](../worker/README.md#stats) |

`check` prints one line per analyzer with its outcome (`OK`, `DEGRADED`, `SKIPPED` or `FAILED`), whether the result was cached or how long it took, and any note, followed by the findings. If an analyzer was skipped or failed, an empty list of findings does not mean the file is clean.

`format` keeps successful Spotless steps' fixes when another step reports an uncorrectable lint. A failed format produces no rewrite. If the file changed during formatting, it is left alone and the command asks you to run it again.

## Mode and report

| Mode | Effect |
|---|---|
| `on`, the default | Hooks analyze, report findings, write the event log and hold a stop once when findings remain |
| `off` | Hooks do nothing: no analysis, no messages to the agent, no event log, no update notices |

The mode is stored in the [settings directory](#state-on-disk) once someone sets it, and takes effect without a restart.

`report` summarizes `events.jsonl` in the [log directory](#state-on-disk):

- Events and sessions, and how long each hook took inside the worker, by harness.
- How long each analyzer took, how often its result was cached, and its outcomes.
- Analyses that failed, by analyzer and error, with when and in which file each last happened.
- Findings reported, by analyzer and rule, and findings withheld.
- How often agents asked Gradle for tasks that repeat the analyzers, and in how many sessions.
- Stops that were held, and whether the findings were fixed by the end of the turn.

It reads the current log only, not the rotated one. It cannot tell an agent's edit from a person's, and it does not compare against PR build results.

## Settings

Environment variables, read when the worker starts.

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

Without `ENTANGLER_JAVA`, the launcher uses the first of JDK 27, 25 and 21 that `/usr/libexec/java_home` finds, and otherwise `java` on `PATH`, which is what Linux uses. Building entangler needs JDK 27. The launcher reaches the worker with `nc -U`, so `nc` must be a netcat with `-U` (OpenBSD netcat or ncat), and says so when it is not. A worker started with no UTF-8 locale in `LC_ALL`, `LC_CTYPE` or `LANG` gets `LC_ALL=C.UTF-8`.

| Default JVM option | Why |
|---|---|
| `-Xms4g -Xmx4g` | A heap that starts at its limit. A heap that shrinks to fit keeps G1 marking. Eight agent sessions' compiler sessions hold up to about 2.4 GB of it |
| `-XX:MaxMetaspaceSize=1g` | Bounds the analyzers' class metadata |
| `-XX:G1IHOP=70` on JDK 27, `-XX:InitiatingHeapOccupancyPercent=70` before it, with `-XX:-G1UseAdaptiveIHOP` | Fixes the threshold at which G1 starts marking |
| `-Djava.util.concurrent.ForkJoinPool.common.parallelism=2` | Keeps the compiler caches' upkeep to two threads |
| `-XX:+ExitOnOutOfMemoryError` | A worker that runs out of memory exits, and the next session start or prompt starts a new one |
| `-Djava.awt.headless=true` | No UI |
| `--sun-misc-unsafe-memory-access=allow --enable-native-access=ALL-UNNAMED` on JDK 24 and later | The analyzers' dependencies use unsafe and native access |
| `--enable-final-field-mutation=ALL-UNNAMED` on JDK 26 and later | The analyzers' dependencies set final fields by reflection |

No collector is chosen, so the worker runs on G1, and no collection runs on a timer, because each one ages the worker's compiled code: see [After a stretch without edits](../bench/README.md#after-a-stretch-without-edits). The [performance record](../bench/README.md#heap-size-at-start) has the heap and collector experiments behind these.

The launcher starts the worker with `GIT_OPTIONAL_LOCKS=0`. Both launchers run on `/bin/dash`.

## The two shapes of an installation

The launcher and the worker tell the two apart by what is beside the launcher's directory.

| Shape | Layout | Built and updated |
|---|---|---|
| Distribution | `bin/entangle`, `bin/entangle-mcp`, `lib/*.jar`, `bridges/`, `sync/` | Unpacked from the archive that `./gradlew :worker:distTar` or `:worker:distZip` writes to `worker/build/distributions`. No source and no Gradle build of entangler |
| Source checkout | `bin/entangle` at the repository's root, the same distribution under `build/install/worker` | `bin/entangle build`, `bin/entangle update` |

Neither writes anything under the installation, but for `build` in a source checkout. In a source checkout a `var/port` file names the port when `ENTANGLER_PORT` does not, which is a convenience for developing with more than one checkout. A distribution reads no such file.

## State on disk

Every directory ends in the port, which tells the installations of one machine apart.

| What | macOS | Linux and others |
|---|---|---|
| Logs and stats | `~/Library/Logs/entangler/<port>/` | `${XDG_STATE_HOME:-~/.local/state}/entangler/<port>/` |
| Cache | `~/Library/Caches/entangler/<port>/` | `${XDG_CACHE_HOME:-~/.cache}/entangler/<port>/` |
| Settings | `~/Library/Application Support/entangler/<port>/` | `${XDG_CONFIG_HOME:-~/.config}/entangler/<port>/` |
| Runtime | `${TMPDIR:-/tmp}/entangler-<uid>/<port>/` | `$XDG_RUNTIME_DIR/entangler/<port>/` when that is set, else as on macOS |

The runtime directory is created for the person alone. A Unix socket's path can have 103 bytes: a temporary directory whose name leaves it no room gives way to `/tmp/entangler-<uid>/<port>/`, and a directory named in `ENTANGLER_RUNTIME` that does is refused.

| Directory | File | What it holds |
|---|---|---|
| Logs | `events.jsonl`, `events.1.jsonl` | The event log and the one before it. It rotates at 64 MB |
| Logs | `stats.jsonl`, `stats.1.jsonl` | The [stats](../worker/README.md#stats) and the previous log. Rotation is at 64 MB |
| Logs | `worker.log` | Starts, errors and syncs |
| Logs | `worker.out`, `worker.1.out` | Output of the JVM and the analyzers. When a worker is started and it is over 8 MB, it is moved aside in place of the one before it |
| Logs | `sync.log` | Appended Gradle output from syncs |
| Cache | `sync/` | [Synced models](../sync/README.md#which-model-a-worktree-uses) |
| Cache | `lint/` | Lint's own cache |
| Cache | `update.json` | The last answer about a newer version |
| Cache | `tmp/` | Baseline slices, one-file lint projects, sync scratch and profiler recordings. The first two are cleared at start. Anything else that nothing has written to for a day is deleted, at start and every hour |
| Settings | `mode` | The mode, once someone sets it |
| Runtime | `worker.sock`, `worker.lock` | The Unix socket and the lock that allows one worker |

Earlier builds kept all of this under the installation's `var/`. Nothing is moved: logs written there stay where they are, and everything under `var/` can be deleted but a source checkout's `var/port` and `var/regression`, where the [regression commands](../regression/README.md) keep their checkouts.

To remove an installation, run `uninstall` and `stop`, then delete the four directories that `where` prints and the installation itself.

`install` also writes:

| Path | What it holds |
|---|---|
| `~/.entangler` | A link to the installation, so hook definitions read the same on every machine |
| `settings.json` in `~/.claude` and every `~/.claude-*` | Command hooks for session start and prompt, HTTP hooks for tool use, stop and subagent stop |
| `hooks.json` in `~/.codex` and every `~/.codex-*` | A command hook for session start and `mcp_tool` hooks for the rest |
| `config.toml` in the same Codex directories | The `entangler` MCP server, between `# >>> entangler` and `# <<< entangler` |

Other settings are preserved; JSON settings may be reformatted.
