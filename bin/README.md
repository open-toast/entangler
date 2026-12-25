# Commands

`bin/entangle <command>` passes a command to the worker and starts the worker first if it is not running. File and directory arguments can be relative. The hooks use two more entry points that are not meant to be run by hand: `bin/entangle hook <harness>` for command hooks and `bin/entangle-mcp`, the MCP server Codex connects to.

| Command | What it does |
|---|---|
| `install [claude] [codex]` | Builds entangler on first use and installs user-level hooks for the named harnesses, both by default |
| `uninstall` | Removes entangler's hooks, its MCP entry in Codex's config and the `~/.entangler` link. Other settings and entangler's own state stay |
| `update` | Runs `git pull --ff-only`, builds the new version beside the running one, restarts the worker on it and reinstalls the hooks. The worker is down for under a second, and the previous build stays in `build/dist.next` |
| `reinstall` | Rewrites the installed hooks to match this build |
| `build` | Builds the worker, the bridges and the sync plugin, and fetches the analyzer jars. Does not start the worker |
| `start`, `stop` | Starts the worker if it is not running, or stops it and waits for it to exit |
| `status` | Uptime, thread pools, cached results, compiler sessions, synced builds, analyzer versions and the build outputs it found. Warns when the worker's JDK differs from the one the repository builds with |
| `check <file>...` | Runs every analyzer on the files as they are on disk and prints all findings, including ones that predate the session |
| `format <file>...` | Applies Spotless's fixes, or buf's where Spotless does not cover the file, and prints what it could not fix |
| `verify <file>...` | Runs detekt and lint through the bridges and through their stock entry points, then prints the stock answer and `verified` or the difference |
| `sync [<path>]` | Syncs every Gradle build in the checkout, by default the one in the current directory. See [sync](../sync/README.md) |
| `repo-check <worktree> [reuse]` | Runs largeapp's repo checks and prints each check's time. With `reuse`, answers from the last run if the worktree and the check jars have not changed |
| `mode [on\|off]` | Shows or sets the mode |
| `report` | Summarizes the event log |
| `metrics [hours]` | Prints the worker's timing metrics for the last 24 hours, or the number given. See [metrics](../worker/README.md#metrics) |

`check` prints one line per analyzer with its outcome (`OK`, `DEGRADED`, `SKIPPED` or `FAILED`), whether the result was cached or how long it took, and any note, followed by the findings. If an analyzer was skipped or failed, an empty list of findings does not mean the file is clean.

`format` keeps the fixes of every Spotless step that succeeded. A step that meets a problem it cannot fix reports it, and that step's own fixes are dropped.

## Mode and report

| Mode | Effect |
|---|---|
| `on`, the default | Hooks analyze, report findings, write the event log and hold a stop once when findings remain |
| `off` | Hooks do nothing: no analysis, no messages to the agent, no event log, no update notices |

The mode is stored with the installation and takes effect without a restart.

`report` summarizes `var/log/events.jsonl`:

- Events and sessions, and how long each hook took inside the worker, by harness.
- How long each analyzer took, how often its result was cached, and its outcomes.
- Findings reported, by analyzer and rule, and findings withheld.
- How often agents asked Gradle for tasks that repeat the analyzers, and in how many sessions.
- Stops that were held, and whether the findings were fixed by the end of the turn.

It reads the current log only, not the rotated one. It cannot tell an agent's edit from a person's, and it does not compare against PR build results.

## Settings

Environment variables, read when the worker starts.

| Variable | Default | Meaning |
|---|---|---|
| `ENTANGLER_THREADS` | Four thirds of the processor count, between 2 and 32 | Analyses that can run at the same time |
| `ENTANGLER_REPO_CHECK_THREADS` | 8 | Repo checks that can run at the same time |
| `ENTANGLER_SESSIONS` | 12 | Compiler sessions cached per type-aware analyzer |
| `ENTANGLER_SESSION_IDLE_MINUTES` | 30 | How long an unused compiler session is kept |
| `ENTANGLER_EDIT_WAIT_MS` | 400 | How long the reply after an edit waits for analysis |
| `ENTANGLER_STOP_WAIT_MS` | 20000 | How long a stop waits for analysis |
| `ENTANGLER_TASK_WAIT_MS` | 15000 | How long the note about Gradle tasks waits for analysis |
| `ENTANGLER_IDLE_MINUTES` | 120 | The worker exits after this long with no hook events and no MCP connection |
| `ENTANGLER_RESULT_DAYS` | 14 | How long an unused stored result is kept |
| `ENTANGLER_METRIC_DAYS` | 400 | How long metrics are kept |
| `ENTANGLER_JAVA` | See below | The `java` executable to run the worker on |
| `JAVA_OPTS`, `ENTANGLER_OPTS` | Empty | JVM options, applied in that order after the defaults below |

For example, to give the worker a larger heap:

```sh
bin/entangle stop
ENTANGLER_OPTS="-Xms3g -Xmx3g" bin/entangle start
```

## How the worker is started

Without `ENTANGLER_JAVA`, the launcher uses the first of JDK 27, 25 and 21 that `/usr/libexec/java_home` finds, and otherwise `java` on `PATH`. Building entangler needs JDK 27.

| Default JVM option | Why |
|---|---|
| `-Xms2g -Xmx2g` | A heap that starts at its limit. A heap that shrinks to fit keeps G1 marking |
| `-XX:MaxMetaspaceSize=1g` | Bounds the analyzers' class metadata |
| `-XX:G1PeriodicGCInterval=60000` | Lets an idle worker collect |
| `-XX:G1IHOP=70` on JDK 27, `-XX:InitiatingHeapOccupancyPercent=70` before it, with `-XX:-G1UseAdaptiveIHOP` | Fixes the threshold at which G1 starts marking |
| `-Djava.util.concurrent.ForkJoinPool.common.parallelism=2` | Keeps the compiler caches' upkeep to two threads |
| `-XX:+ExitOnOutOfMemoryError` | A worker that runs out of memory exits, and the next session start or prompt starts a new one |
| `-Djava.awt.headless=true` | No UI |
| `--sun-misc-unsafe-memory-access=allow --enable-native-access=ALL-UNNAMED` on JDK 24 and later | The analyzers' dependencies use unsafe and native access |
| `--enable-final-field-mutation=ALL-UNNAMED` on JDK 26 and later | The analyzers' dependencies set final fields by reflection |

No collector is chosen, so the worker runs on G1. The [performance record](../bench/README.md#heap-size-at-start) has the heap and collector experiments behind these.

The worker's git commands run with `GIT_OPTIONAL_LOCKS=0`, so a `git status` from a hook never rewrites a checkout's index. Both launchers run on `/bin/dash`, which starts faster than macOS's `/bin/sh`.
