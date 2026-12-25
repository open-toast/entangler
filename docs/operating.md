# Operating entangler

[Install](../README.md#install) once; hooks then work in every git checkout with `gradlew` at its root. Commands below follow `bin/entangle`. File and checkout paths may be relative or absolute.

## Commands

| Command | Behavior |
|---|---|
| `build` | Build the worker, bridges and sync plugin; fetch analyzer jars without starting the worker |
| `update` | Pull with `git pull --ff-only`, build into `build/dist.next` while the worker runs, then stop, swap distributions, start and `reinstall` |
| `reinstall` | Refresh installed harness hooks; migrate old per-repository installations to user settings |
| `start` | Start the worker if absent |
| `stop` | Stop the worker and wait for exit; never starts one |
| `status` | Show runtime, pools, results, compiler sessions, synced builds, analyzer versions and available build outputs |
| `check <file>...` | Analyze disk content, including findings that predate a session |
| `format <file>...` | Apply Spotless's corrections, or buf's where Spotless does not cover the file; report uncorrectable lints |
| `verify <file>...` | Check with detekt and lint bridges compared against their stock entry points; print the stock answer and `verified` or the difference |
| `repo-check <worktree>` | Run repo checks with per-check timings |
| `repo-check <worktree> reuse` | Reuse the last run when the worktree and check jars match |
| `install [claude] [codex]` | Build on first use and install user-level hooks for the named harnesses, or both |
| `uninstall` | Remove entangler's hooks, marked MCP entries and installation link; preserve other settings and local analysis state |
| `sync [<path>]` | Sync every build in the checkout; default to the current directory. See [sync](sync.md) |
| `mode [on\|off]` | Read or change guidance mode |
| `report` | Summarize the current event log |
| `metrics [hours]` | Merge hourly metrics; default to 24 hours |

Commands needing a worker start it if absent. Bare `bin/entangle` prints the command list. `hook claude` and `bin/entangle-mcp` serve installed hooks.

An update's measured downtime is 0.85 s: stop 0.51 s, swap 0.001 s, start 0.34 s. The previous distribution remains in `build/dist.next`. To remove entangler, run `bin/entangle uninstall`, then `bin/entangle stop`.

`check` prints each analyzer's outcome, cached status or run time, notes and findings. Outcomes are `OK`, `DEGRADED`, `SKIPPED` and `FAILED`; an empty result with a skip or failure is not evidence of a clean file. `format` keeps corrections from successful Spotless steps even when another step reports an uncorrectable lint; that step's corrections are discarded.

## Mode and report

| Mode | Effect |
|---|---|
| `on` (default) | Analyze, log and deliver new findings; block a stop once with unresolved findings |
| `off` | Disable hook analysis, guidance, event logging and update notices |

Mode is persisted for the installation and can change while the worker runs. Environment settings require a restart.

`report` reads the current `var/log/events.jsonl` and summarizes:

- Events, sessions and worker hook timings by harness and event.
- Analyzer timings, cached counts and outcomes.
- Findings delivered by analyzer and rule, including those first delivered at a stop; withheld findings.
- Requests for Gradle tasks the analyzers repeat, and sessions making them.
- Blocked stops and findings resolved or still present at turn end.

The report excludes the rotated log. Scoring guidance against build results or distinguishing agent edits from human edits is not implemented.

## Settings

| Variable | Default | Meaning |
|---|---|---|
| `ENTANGLER_THREADS` | Four thirds of available processors, bounded from 2 to 32 | Concurrent analyses |
| `ENTANGLER_REPO_CHECK_THREADS` | 8 | Concurrent repo checks |
| `ENTANGLER_SESSIONS` | 12 | Kept compiler sessions per type-aware analyzer |
| `ENTANGLER_SESSION_IDLE_MINUTES` | 30 | Close unused compiler sessions after this interval |
| `ENTANGLER_METRIC_DAYS` | 400 | Hourly metrics retention |
| `ENTANGLER_RESULT_DAYS` | 14 | Expire unused stored results |
| `ENTANGLER_EDIT_WAIT_MS` | 400 | Analysis wait budget after an edit |
| `ENTANGLER_STOP_WAIT_MS` | 20000 | Analysis wait budget at a stop |
| `ENTANGLER_TASK_WAIT_MS` | 15000 | Analysis wait budget for Gradle-task advice |
| `ENTANGLER_IDLE_MINUTES` | 120 | Worker idle-exit interval, with no MCP connections |
| `JAVA_OPTS`, `ENTANGLER_OPTS` | Empty | JVM options, applied in this order after launcher defaults |
| `ENTANGLER_JAVA` | JDK discovery | Java executable |

For example, after stopping the worker:

```sh
ENTANGLER_OPTS="-Xms3g -Xmx3g" bin/entangle start
```

[Launcher JVM options](../worker/README.md#launcher-jvm-options) lists defaults and JDK discovery. The launcher runs git with `GIT_OPTIONAL_LOCKS=0`, preventing optional index writes.

Requirements beyond [installation](../README.md#install):

- Artifact repository access for analyzer dependencies.
- Built lint models and compiled module outputs in a worktree of the repository for type-aware analysis. `status` lists available artifacts; `check <file>` explains missing inputs.
- JDK 27 to build. `status` warns when the worker's JDK differs from the repository's build JDK.

## State on disk

Locations are relative to the entangler installation.

| Location | Contents and lifetime |
|---|---|
| `build/dist/` | Worker, bridge and sync jars, plus the sync init script |
| `build/dist.next/` | Update build, then the previous distribution after the swap |
| `build/dist/commit` | Build commit; empty outside a git checkout |
| `var/update.json` | Last remote update answer, its time and associated build |
| `var/mode` | Guidance mode; defaults to `on` |
| `var/run/worker.sock`, `var/run/worker.lock` | Unix endpoint and single-worker lock |
| `var/port` | HTTP port used by Claude Code hooks |
| `var/tools/` | Fetched analyzer jars |
| `var/sync/` | [Synced models](sync.md#which-model-a-worktree-uses) |
| `var/cache/results.sqlite` | Protokt results: at most 200,000 rows, expiring after the configured idle interval |
| `var/cache/lint/` | Lint's cache |
| `var/metrics/metrics.sqlite` | Hourly histograms |
| `var/log/worker.log` | Starts, errors, bridge fallbacks and sync/fetch activity |
| `var/log/worker.out` | JVM and analyzer output |
| `var/log/sync.log`, `var/log/fetch.log` | Gradle output from syncs and analyzer fetches |
| `var/log/events.jsonl`, `var/log/events.1.jsonl` | Current and preceding event logs, rotated at 64 MB |
| `var/tmp/` | Baseline slices, one-file projects and sync scratch; startup clears baseline slices and one-file projects |

The worker keeps 4,000 results in memory ahead of SQLite, sharing identical in-flight runs. Writes are batched on a separate thread. Agent sessions expire after 12 idle hours. See [worker](../worker/README.md#workspace-workspace) for model and classpath refresh intervals.

Installation points `~/.entangler` at this checkout. It writes hooks in `settings.json` under `.claude` and `.claude-*` homes, and hooks plus a marked MCP entry in `hooks.json` and `config.toml` under `.codex` and `.codex-*` homes. Other settings are preserved. Hook definitions use the installation link and a loopback URL without a token.

## Metrics store

A series is a name plus dimensions separated by `|`, for example `analysis µs|lint|OK|kept session`. SQLite holds one compressed HdrHistogram per series per hour, with two significant digits. Recording updates memory; housekeeping flushes every 30 s and shutdown flushes again.

```sh
bin/entangle metrics 6
```

The command merges the window and prints count, mean, p50, p90, p99 and maximum. It displays `µs` series in milliseconds and counting series as counts. Recent events may await a flush.

| Series | Measures |
|---|---|
| `hook µs` by harness and event | Time inside the worker, excluding transport and process starts |
| `analysis µs` by analyzer, outcome and kept/new session | Analyzer execution and compiler-session setup |
| `plan µs` by analyzer | Planning before execution |
| `wait for a thread µs` by analyzer and priority | Scheduling delay |
| `requests` by analyzer and answer source | Memory hits, shared runs, disk hits, runs and skips |
| `sessions built\|<analyzer>\|<reason>\|<need>` | Reasons: `first use`, `inputs changed`, `closed idle`, `evicted`. Need: `waited on` or `ahead of need` |
| `edit replies\|complete`, `edit replies\|late\|<analyzers>` | Whether analysis finished within the edit reply |
| `gap before an urgent check ms`, `jobs waiting at an urgent check` | Idle gaps and backlog |
| `sessions active within a minute`, `content bytes` | Load; `content bytes` records Kotlin string length |
| `tree state after a shell command µs`, `tree state at stop µs` | Git scanning |
| `repo checks at stop µs` by `ran`/`reused` | Repo-check work |
| `findings told` by analyzer | Number delivered per event |
| `gradle tasks` by verdict | Requests for repeated analysis |
| `heap used MB`, `collecting ms per half minute` | Heap and collection time while hooks are active |

Read raw aggregates without changing the store:

```sh
sqlite3 -readonly var/metrics/metrics.sqlite \
  'SELECT hour, name, count, mean, highest FROM series ORDER BY hour DESC, name;'
```

`hour` is the Unix epoch hour; `(hour, name)` is the primary key. Raw units follow the series name. The `histogram` blob supplies window percentiles; averaging hourly percentiles does not.

## Working on entangler

- `buildSrc` convention plugins configure each module. Configuration cache and isolated projects are enabled.
- Spotless formats Kotlin and Kotlin scripts with ktlint, protobuf with buf, and the version catalog. Kotlin allows 145-character lines and uses no custom rule set. The buf plugin lints protobuf with a shared configuration.
- Tests use JUnit Jupiter and Truth. Run needed test tasks by name, such as `./gradlew :worker:test :sync:test`.
- Installed hooks analyze entangler's own Kotlin, scripts, protobuf and version catalog through the same wiring.

## Limits

| Area | Limit |
|---|---|
| Discovery | The git checkout must have `gradlew` at its root; nested builds with their own wrapper are not synced |
| First use | The first changed file in an unsynced checkout starts Gradle there in the background; findings arrive after sync |
| Worker start | The first prompt of any session starts an absent worker, whether or not the session is in a Gradle checkout |
| Codex lifecycle | Restarting the worker ends the MCP connection; restart an open Codex session to restore hooks |
| Codex trust | Changed hooks must be trusted again in every Codex home; session-start guidance arrives with the first turn |
| Files | Shell discovery covers `.kt`, `.kts`, `.java`, `.proto` and `.toml`, at most 40 files per survey; hook reads ignore files over 1,000,000 bytes and files under `build/` |
| Shell edits | Analysis starts after the command; findings arrive at a later event. Commits made in the checkout count as session changes; checkout, pull, rebase and reset do not |
| Existing edits | Uncommitted files discovered on a survey are adopted as session changes, compared with committed content |
| Git operations | Unfinished merges, rebases, cherry-picks and reverts suppress shell adoption, Gradle-task advice and repo checks |
| Invalid content | A failed Spotless analysis withholds all hook findings for that content. Degraded typed detekt withholds its findings and lint's |
| Classpaths | Uncompiled sibling sources are not passed to the analyzers; sibling-source analysis is not implemented |
| Rebuilds | Background refresh can leave the first check using an older compiler session. Java-only recompilation is noticed when its jar is rebuilt |
| Lint scope | A detector reading the module directory sees a one-file project; Java uses lint's stock entry point |
| Repo checks | Checks that enumerate tracked files through git miss new files until added |
| Outside coverage | XML resource analysis, compilation and tests are not run by the file analyzers |
| Private APIs | Some compiler caches are cleared by private field name; a missing field is reported once in `worker.out` and that cache is left for JVM collection |

Gradle-task advice compares all changed source files with the branch's base against `origin`'s default branch, regardless of the projects named in the command. Each task is considered separately. No advice is given for a task when its inputs changed outside analyzer coverage, an analyzer could not check a file, or the branch changes more than 400 source files (40 for type-aware tasks). Commands always run unchanged; the advice can affect later commands only.

Earlier coverage, before Spotless replaced the ktlint bridge, sampled 120 files per source set in one worktree:

| Source set | Lint | detekt with type resolution |
|---|---|---|
| `main` | 107 OK, 13 skipped | 103 OK, 4 degraded, 13 skipped |
| `test` | 101 OK, 19 skipped | 81 OK, 20 degraded, 19 skipped |
| `testFixtures` | 115 OK, 5 skipped | 115 OK, 5 skipped |
| `androidTest` | 86 OK, 34 skipped | 18 OK, 68 degraded, 34 skipped |

Degraded tests referenced uncompiled siblings; missing lint models caused skips. [Sync limits](sync.md#limits) cover unsupported wiring; the [performance record](../bench/README.md#what-is-left) records remaining latency work.
