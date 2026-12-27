# Commands

`bin/entangle <command>` talks to the worker over its Unix socket. Commands that need the worker start it if necessary. File and directory arguments can be relative and contain spaces; tabs and line breaks are refused.

Hooks use `bin/entangle hook <harness>` and `bin/entangle-mcp`. A hook needs a harness name; omitting it gets an empty reply.

| Command | What it does |
|---|---|
| `install [claude] [codex]` | Builds entangler on first use and installs user-level hooks for the named harnesses, both by default |
| `uninstall` | Removes entangler's hooks, its MCP entry in Codex's config and the `~/.entangler` link. Other settings and entangler's own state stay |
| `update` | Runs `git pull --ff-only`, then `build`, `start` and `reinstall` |
| `reinstall` | Rewrites the installed hooks to match this build |
| `build` | Builds into `build/install/worker.next` and fetches analyzer jars, stops the worker, swaps distributions and restarts it if it was running. The previous build stays in `build/install/worker.next` |
| `start` | Starts the worker if it is not running |
| `stop` | Asks for the worker's pid, requests shutdown, waits five seconds, then signals it and finally kills it if necessary |
| `ping` | Prints the worker's pid |
| `status` | Process, HTTP port, mode, the commit the build was made from (uncommitted changes do not count), MCP connections, jobs, caches, synced builds, analyzer versions and build outputs. Warns when the worker's JDK differs from the repository's daemon toolchain |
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

The mode is stored with the installation and takes effect without a restart.

`report` summarizes `var/log/events.jsonl`:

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
ENTANGLER_OPTS="-Xms3g -Xmx3g" bin/entangle start
```

## How the worker is started

Without `ENTANGLER_JAVA`, the launcher uses the first of JDK 27, 25 and 21 that `/usr/libexec/java_home` finds, and otherwise `java` on `PATH`, which is what Linux uses. Building entangler needs JDK 27. The launcher reaches the worker with `nc -U`, so `nc` must be a netcat with `-U` (OpenBSD netcat or ncat), and says so when it is not. A worker started with no UTF-8 locale in `LC_ALL`, `LC_CTYPE` or `LANG` gets `LC_ALL=C.UTF-8`.

| Default JVM option | Why |
|---|---|
| `-Xms2g -Xmx2g` | A heap that starts at its limit. A heap that shrinks to fit keeps G1 marking |
| `-XX:MaxMetaspaceSize=1g` | Bounds the analyzers' class metadata |
| `-XX:G1IHOP=70` on JDK 27, `-XX:InitiatingHeapOccupancyPercent=70` before it, with `-XX:-G1UseAdaptiveIHOP` | Fixes the threshold at which G1 starts marking |
| `-Djava.util.concurrent.ForkJoinPool.common.parallelism=2` | Keeps the compiler caches' upkeep to two threads |
| `-XX:+ExitOnOutOfMemoryError` | A worker that runs out of memory exits, and the next session start or prompt starts a new one |
| `-Djava.awt.headless=true` | No UI |
| `--sun-misc-unsafe-memory-access=allow --enable-native-access=ALL-UNNAMED` on JDK 24 and later | The analyzers' dependencies use unsafe and native access |
| `--enable-final-field-mutation=ALL-UNNAMED` on JDK 26 and later | The analyzers' dependencies set final fields by reflection |

No collector is chosen, so the worker runs on G1, and no collection runs on a timer, because each one ages the worker's compiled code: see [After a stretch without edits](../bench/README.md#after-a-stretch-without-edits). The [performance record](../bench/README.md#heap-size-at-start) has the heap and collector experiments behind these.

The launcher starts the worker with `GIT_OPTIONAL_LOCKS=0`. Both launchers run on `/bin/dash`.

## State on disk

Paths below are relative to the installation.

| Path | What it holds |
|---|---|
| `build/install/worker/` | The worker's distribution: its jars in `lib/`, the analyzer bridges in `bridges/`, and the sync jar and init script in `sync/` |
| `build/install/worker.next/` | The next distribution while it builds, then the previous build |
| `var/run/worker.sock`, `var/run/worker.lock` | The Unix socket and the lock that allows one worker |
| `var/port` | The loopback HTTP port, read at worker start |
| `var/mode` | The mode |
| `var/update.json` | The last answer about a newer version |
| `var/tools/` | Fetched analyzer jars |
| `var/sync/` | [Synced models](../sync/README.md#which-model-a-worktree-uses) |
| `var/cache/lint/` | Lint's own cache |
| `var/log/stats.jsonl`, `var/log/stats.1.jsonl` | The [stats](../worker/README.md#stats) and the previous log. Rotation is at 64 MB |
| `var/log/worker.log` | Starts, errors, syncs and fetches |
| `var/log/worker.out` | Output of the JVM and the analyzers |
| `var/log/sync.log`, `var/log/fetch.log` | Appended Gradle output from syncs and analyzer fetches |
| `var/log/events.jsonl`, `var/log/events.1.jsonl` | The event log and the one before it. It rotates at 64 MB |
| `var/tmp/` | Baseline slices, one-file lint projects and sync scratch. The first two are cleared at start |

`install` writes outside the installation:

| Path | What it holds |
|---|---|
| `~/.entangler` | A link to the installation, so hook definitions read the same on every machine |
| `settings.json` in `~/.claude` and every `~/.claude-*` | Command hooks for session start and prompt, HTTP hooks for tool use, stop and subagent stop |
| `hooks.json` in `~/.codex` and every `~/.codex-*` | A command hook for session start and `mcp_tool` hooks for the rest |
| `config.toml` in the same Codex directories | The `entangler` MCP server, between `# >>> entangler` and `# <<< entangler` |

Other settings are preserved; JSON settings may be reformatted.
