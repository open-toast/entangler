# Operating entangler

The [root README](../README.md) describes installation and the feedback loop; [worker](../worker/README.md) explains scheduling and compiler reuse. A `<path>` below is any path in a checkout, relative or not, and `sync` takes the current directory when given none. State belongs to this entangler installation under `var/`.

## Commands

| Command after `bin/entangle` | Behavior |
|---|---|
| `build` | Build worker and bridges and fetch analyzer jars; does not start the worker |
| `update` | Pull the checkout with `git pull --ff-only` and build beside the running worker, then stop it, swap the build in, start it and `reinstall`. The hooks of open sessions fail for the seconds between |
| `reinstall` | Write again the hooks of each harness that has them. An installation made for chosen repositories moves to one for every session |
| `start` | Start the worker if absent |
| `status` | Show worker, pool, cache, compiler sessions, runtime JDK, each build's synced model, analyzer versions and available built artifacts |
| `check <file>...` | Run applicable file analyzers on disk content, including findings already present before an agent session |
| `format <file>...` | Rewrite files as Spotless would. A file with an error formatting cannot correct is left as it is, as Spotless leaves it |
| `verify <file>...` | `check`, with detekt, typed detekt and lint also run through their stock entry points. Prints the stock answer and `verified`, or how the bridge's answer differs |
| `repo-check <worktree>` | Run repository checks now, with per-check timings |
| `repo-check <worktree> reuse` | Answer as a stop would: reuse the previous result if the tree and check jars are unchanged |
| `install [claude] [codex]` | Build on first use and write the hooks of the harnesses named, or of both, into the settings of every install of them |
| `uninstall` | Remove entangler's hook handlers, marked MCP config entries and link, preserving other settings |
| `sync [<path>]` | Read from Gradle, now, how the builds of the checkout at the path wire their static analysis. See [sync](sync.md) |
| `mode [on\|off]` | Read or change guidance mode |
| `report` | Summarize the current event log |
| `metrics [hours]` | Merge hourly metrics over the requested window; defaults to 24 hours |
| `stop` | Stop the worker and wait for exit; never starts a worker |

Commands that need a worker start it if absent. Bare `bin/entangle` prints the worker command list. Hook integrations use `hook claude` or the `bin/entangle-mcp` transport; these are installation endpoints, not commands needed during ordinary operation.

`check` prints each analyzer's outcome, whether its result was cached or its run time, notes and findings. Outcome names are `OK`, `DEGRADED`, `SKIPPED` and `FAILED`. Read notes before interpreting an empty result as a clean file: a missing build model or unresolved classpath can prevent analysis.

## Mode

| Guidance mode | Effect |
|---|---|
| `on` (default) | Analyze, log, deliver new findings and block a stop once when findings remain |
| `off` | Disable hook analysis and guidance |

A shell command that asks Gradle for tasks that only repeat the analyzers runs as written, and the agent is told what the analyzers find in the source files the branch changes. `report` counts these requests and the sessions that made them, which shows whether the advice keeps agents from asking.

A mode change takes effect while the worker runs and applies to this worker, not one agent session. Startup environment settings require a worker restart.

## Report

`bin/entangle report` reads `var/log/events.jsonl`. It reports:

- Event and session counts, hook timing by harness and event.
- Analyzer run timings, cached counts and outcomes.
- Findings delivered by analyzer and rule, and findings withheld for compile errors.
- Stops, blocked stops, and findings resolved or still present at turn end.

The report reads the current log only. Rotation keeps the preceding log as `events.1.jsonl`. The log records what fired and what disappeared; scoring findings against PR build results and distinguishing agent work from human work are not built.

## Settings

Environment settings are read when the worker starts. After stopping it, use `ENTANGLER_OPTS="-Xms3g -Xmx3g" bin/entangle start` to change the heap. JVM options follow the start-script pattern: `DEFAULT_JVM_OPTS` in `bin/entangle`, then `JAVA_OPTS`, then `ENTANGLER_OPTS`. Later values for the same option win. For example, `ENTANGLER_OPTS=-XX:+UseZGC` switches collectors; the defaults do not explicitly select one. The measured default remains G1 with a 2 GB heap starting at its limit.

| Variable | Default | Meaning |
|---|---|---|
| `ENTANGLER_THREADS` | A third more than the cores, at most 32 | Analyses at once |
| `ENTANGLER_REPO_CHECK_THREADS` | 8 | Repo checks at once |
| `ENTANGLER_SESSIONS` | 12 | Kept sessions per type-aware analyzer |
| `ENTANGLER_SESSION_IDLE_MINUTES` | 30 | When an unused kept session is closed |
| `ENTANGLER_METRIC_DAYS` | 400 | Days of hourly metrics retained |
| `ENTANGLER_RESULT_DAYS` | 14 | When an unused result leaves the store |
| `ENTANGLER_EDIT_WAIT_MS` | 400 | How long a reply after an edit waits for analyses |
| `ENTANGLER_STOP_WAIT_MS` | 20000 | How long a stop waits |
| `ENTANGLER_TASK_WAIT_MS` | 15000 | How long advice about Gradle tasks waits for the analyzers before nothing is said |
| `ENTANGLER_IDLE_MINUTES` | 120 | When an unused worker exits |
| `JAVA_OPTS`, `ENTANGLER_OPTS` | Empty | Additional JVM options, applied in this order after launcher defaults |
| `ENTANGLER_JAVA` | JDK discovery | The `java` executable to run |

Without `ENTANGLER_JAVA`, the launcher looks for JDK 27, then 25, then 21, then uses `java` on `PATH`. Defaults set equal initial and maximum heaps, bound metaspace, allow periodic G1 collection, fix marking at 70%, cap the common fork-join pool at 2, exit on out-of-memory errors and run headless. JDK 24+ also gets unsafe/native-access permissions. See [launcher options](../worker/README.md#launcher-jvm-options) for each flag and its reason. JDK 27 enables compact object headers by default.

The worker exits after its idle interval when no MCP connections remain. The first prompt of any session starts it again, whether or not the session is in a Gradle checkout: a hook that found no worker would show as failed.

## State on disk

| Location, relative to entangler | Contents and lifetime |
|---|---|
| `build/dist/` | Built worker, bridge and sync jars, and the Gradle init script a sync runs |
| `build/dist.next/` | The build before the last update, which the next update builds over before it is swapped in |
| `build/dist/commit` | The commit the build was made from; empty when it was built outside a git checkout |
| `var/update.json` | The commit `main` was at when last looked up, for which build, and when |
| `var/mode` | The guidance mode; `on` if absent |
| `var/run/worker.sock`, `var/run/worker.lock` | Unix endpoint and single-worker lock |
| `var/port` | HTTP port used in Claude Code hook URLs |
| `var/tools/` | Downloaded analyzer jars |
| `var/sync/` | What each build's projects reported to a sync, per state of the build logic; removed 14 days after last written |
| `var/cache/results.sqlite` | Protokt analysis results: at most 200,000 rows, expired 14 days after last use by default |
| `var/metrics/metrics.sqlite` | Hourly histograms, retained 400 days by default |
| `var/log/worker.log` | Worker starts and errors, and each time a bridge failed and the stock entry point answered |
| `var/log/worker.out` | What the JVM and the analyzers print |
| `var/log/sync.log` | What Gradle printed in each sync |
| `var/log/events.jsonl`, `var/log/events.1.jsonl` | Append-only event log, rotated at 64 MB |
| `var/tmp/` | Baseline slices and one-file analysis projects; scratch is cleared at worker startup |

Caffeine keeps 4,000 results in memory in front of SQLite and shares identical in-flight runs. SQLite result writes happen in batches on a separate thread. Configs and jars are checked at most once a second. Model choice and classpath rebuild checks refresh after replies, so the first check after a build may use the previous compiler session. Agent session state expires after 12 idle hours; compiler sessions have their separate count and idle limits.

Installation writes outside `var/`, under your home directory: the link `~/.entangler` to this installation, hooks in the `settings.json` of each Claude Code install, and hooks and a marked `entangler` MCP server block in the `hooks.json` and `config.toml` of each Codex install. An install is the directory `.claude` or `.codex`, or one named after it with a suffix, such as `.claude-second`. Other settings in those files are kept. What is written names the launcher through the link and holds nothing else of this machine, so the files can be shared between machines. Uninstall removes those entries and the link without deleting the local state above.

What the machine needs beyond the README's line:

- Artifact repository access, for `build` to fetch the analyzer jars.
- Generated lint models and compiled module outputs in some worktree, for type-aware analysis. `status` lists what it found, and `check <file>` shows each analyzer's outcome for a file.
- JDK 27 to build. JDK 25 or 21 can also run the worker, and `status` warns when the worker's JDK differs from the one the repository builds on.

Codex runs its session-start hook when the first turn begins, so what entangler says at the start of a session appears with the first prompt.

## Metrics store

A series is a metric name plus dimensions, separated by `|`, such as `analysis µs|lint|OK|kept session`. Each series has one compressed HdrHistogram per hour in SQLite. Recording updates an in-memory recorder without waiting; housekeeping flushes every 30 s and shutdown also flushes. Histograms use two significant digits.

```sh
bin/entangle metrics 6
```

The table merges histograms over that window and shows value count, mean, p50, p90, p99 and highest. Names containing `µs` are displayed in milliseconds. Counting series show their count rather than percentiles. Recent events may still be awaiting the next flush.

| Series family | How to use it |
|---|---|
| `hook µs` by harness and event | Measure the delay the harness sees |
| `analysis µs` by analyzer, outcome and kept/new session | Separate warm analysis from compiler-session setup |
| `plan µs` by analyzer | Measure what a check costs before any analyzer runs: reading the analyzer's jars, rules and classpath |
| `wait for a thread µs` by analyzer and priority | Distinguish scheduling delay from analyzer work |
| `requests` by analyzer and answer source | Compare memory hits, shared runs, disk hits, actual runs and skip reasons |
| `sessions built\|<analyzer>\|<reason>\|<need>` | Count compiler sessions built and why: `first use`, `inputs changed` (the module or something on its classpath was rebuilt, or rules or config changed), `closed idle`, `evicted`. `waited on` means an agent's reply needed the result; `ahead of need` means a read started it. |
| `edit replies\|complete`, `edit replies\|late\|<analyzers>` | Count replies after an edit that went out `complete`, and those that went out `late` with the analyzers still running |
| `gap before an urgent check ms`, `jobs waiting at an urgent check` | Relate idle gaps and backlog to latency |
| `sessions active within a minute`, `content bytes` | Describe load; `content bytes` currently records the Kotlin string length |
| `tree state at stop µs`, `repo checks at stop µs` | Distinguish git scanning from reused or rerun repo checks |
| `findings told` by analyzer | Count delivered findings; each recorded value is the number delivered in that event |
| `heap used MB`, `collecting ms per half minute` | Watch memory use and collection time while hooks are active |

For raw hourly aggregates, open the store read-only:

```sh
sqlite3 -readonly var/metrics/metrics.sqlite \
  'SELECT hour, name, count, mean, highest FROM series ORDER BY hour DESC, name;'
```

`hour` is the Unix epoch hour; raw values use the unit in the series name. The primary key is `(hour, name)`. The `histogram` blob stores the compressed histogram used by the command to compute percentiles; hourly percentiles cannot be averaged to obtain a window percentile. Expiry removes old hours according to `ENTANGLER_METRIC_DAYS`.

## Working on entangler

- Build logic lives in `buildSrc`. Each `entangler.*` convention plugin is a few calls to functions that own one library's configuration: `lintKotlin`, `lintProtobuf`, `lintVersionCatalog`, `kotlinModule`, `generateProtobuf` and `benchmarks`. The build runs with the configuration cache and isolated projects.
- Spotless formats Kotlin and Kotlin scripts with ktlint, protobuf with buf, and the version catalog. Kotlin lines run up to 145 characters, and no rule set beyond ktlint's own is used. The buf plugin lints protobuf under a shared buf configuration. `./gradlew check` runs all of it with the tests.
- Tests are JUnit Jupiter tests with Truth assertions.
- Entangler checks itself: once installed, a session in its checkout gets Spotless's findings on what it changes, and `bin/entangle format <file>` rewrites a file as `spotlessApply` would.

## Limits

Coverage measured with 120 files per source set in one worktree:

| Source set | Lint | Detekt with type resolution |
|---|---|---|
| `main` | 107 OK, 13 skipped | 103 OK, 4 degraded, 13 skipped |
| `test` | 101 OK, 19 skipped | 81 OK, 20 degraded, 19 skipped |
| `testFixtures` | 115 OK, 5 skipped | 115 OK, 5 skipped |
| `androidTest` | 86 OK, 34 skipped | 18 OK, 68 degraded, 34 skipped |

Ktlint and syntax-only detekt were OK on all 120 files in every source set. Models now name their covered source directories, including test fixtures, Android tests, variant directories and added test directories. Test fixtures are not test sources. A `customTest` directory is covered when a built model names it.

Typed detekt is degraded on some Android tests and unit tests that reference an uncompiled sibling in the same source set; lint's findings for those files are withheld even when lint reports OK. Passing sibling sources as context is the next work. Most skipped Android tests are in the app module, none of whose lint models a worktree had built. Other missing models still prevent type-aware coverage.

- The first check of a worker that has just started is slow. In a live session seconds after a start it took 2.5 s (lint 2.45 s, typed detekt 1.80 s, detekt 1.03 s, ktlint 0.43 s), so the reply after that edit left after its 400 ms wait and the three findings blocked the stop instead.
- A change made through the shell is found after the command ends, so its findings arrive with the next event, not with the command's own result. A commit made in the checkout counts as the session's change; a checkout, pull, rebase or reset does not.
- Advice about Gradle tasks covers the source files the branch changes and nothing else, whatever part of the repository the command's tasks cover. A check that needs the whole module, such as an unused resource, is left to CI.
- Advice reaches the agent with the command's result, so it cannot spare the command it is about, only later ones. In local transcripts agents often asked Gradle for these tasks (`bench/tasks.py`).
- A file that does not compile against the last built classpath yields no type-aware findings. An edit that depends on another file changed in the same session is in this group, because analyzers do not receive the session's other changed files yet.
- The worker looks for rebuilt modules after it answers a check, at most once a second, so the first check after a build may still use the kept session from before it. The stop re-analyzes every changed file.
- A module that recompiles only Java is noticed when its jar is rebuilt, not before.
- Lint analyzes a one-file copy of the module, so a check that reads the module directory itself sees only that file. largeapp's `a custom check` reads `src/testFixtures` this way and cannot fire here.
- Repo checks that list files through git do not see a file the session created and has not added.
- A file that already differed from the commit when a session first looked at its checkout counts as the session's from then on.
- Java sources go through lint's stock entry point.
- XML resources, PR size, dependency and feature-flag checks, compile errors and test failures are not covered.
- That analyses running at once do not disturb each other is tested (`bench/consistency.py`), not proven.
- Configs, baselines and jars are re-read at most once a second.
- Some compiler caches cleared between requests are reached by private field name. A version that renames one is reported once in `var/log/worker.out`, and that cache then waits for the JVM to drop it.
- The event log records what fired. Scoring it against PR build results is not built.

See the [performance record](../bench/README.md#what-is-left) for remaining source coverage and latency work. The busy thread is removed; the heap stays 2 GB and starts there; G1 stays.
