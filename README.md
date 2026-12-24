# entangler

Tells an AI coding agent, at the moment it edits a file, which static-analysis failures the edit introduces. One warm worker per machine hosts the repository's real analyzers and answers harness hooks in tens of milliseconds, without running Gradle.

![An entangled pair: a rule over there and an edit right here, joined through entangler](docs/epr.svg)

Status: demo. largeapp is the only profile.

## Why

Share of static-analysis failures in a large project's pull request builds, by analyzer:

| Check | Share of failures |
|---|---|
| Android lint | about half |
| detekt with type resolution | about a quarter |
| detekt | about a fifth |
| Repo checks | a few percent |

Each rule lives outside the file being edited: in a rule jar, a config or a baseline. The goal is to surface these failures at edit time without running the heavy Gradle validation tasks.

## Terms

| Term | Meaning |
|---|---|
| Harness | The agent runtime: Claude Code or Codex. |
| Hook | An event a harness sends when a session starts, before and after a tool call, and when the agent is about to stop. |
| Worker | The single JVM process per machine that hosts the analyzers. |
| Analyzer | A static-analysis tool hosted in the worker with the repository's own version, rule jars, configs and baselines. |
| Bridge | A small jar loaded next to an analyzer's jars that keeps its compiler state alive between requests. |
| Kept session | An analyzer's compiler state for one module classpath. It stays alive between requests and serves every worktree with that classpath. |
| Pool | The fixed set of threads that run analyses. |
| Lane | Something only one analysis may use at a time: a kept session. Analyses in one lane take turns. Analyses in different lanes, or in none, run side by side. |
| Profile | A JSON file naming where a repository keeps its tool versions, configs, baselines, rule jars and build outputs. |
| Finding | One problem an analyzer reports. |
| Starting content | A file's content before the session changed it. Findings already present there are never reported. |

## Architecture

```mermaid
flowchart TB
    subgraph HARNESS["Agent harnesses"]
        CC["Claude Code<br/>http hooks"]
        CX["Codex<br/>mcp_tool hooks"]
        CLI["bin/entangler<br/>check, status, report"]
    end

    subgraph WORKER["Worker: one warm JVM per machine"]
        subgraph TRANSPORT["Transport"]
            HTTP["Loopback HTTP"]
            SOCK["Unix socket<br/>MCP and line protocol"]
        end
        GUIDE["Guidance<br/>session state, starting vs current content,<br/>what to wait for and what to say"]
        SCHED["Scheduler<br/>cached results, shared in-flight runs"]
        POOL["Pool<br/>the most urgent job whose lane is free"]
        subgraph ANALYZERS["Analyzers: one isolated class loader each"]
            KT["ktlint<br/>as Spotless runs it"]
            DL["detekt"]
            DT["detekt with type resolution<br/>kept sessions, a lane each"]
            LI["Android lint<br/>kept sessions, a lane each"]
        end
        RC["Repo checks<br/>own pool, a job per check"]
        WS["Workspace<br/>profile, worktrees, lint-model classpaths,<br/>sliced baselines, analyzer jars"]
        CACHE[("Results<br/>memory in front of SQLite")]
        LOG[("Event log")]
    end

    subgraph REPO["Repository worktrees, read only"]
        SRC["Configs, baselines, version catalog"]
        OUT["Build outputs<br/>lint models, class directories, rule jars"]
    end

    CC --> HTTP
    CX --> SOCK
    CLI --> SOCK
    HTTP --> GUIDE
    SOCK --> GUIDE
    GUIDE --> SCHED
    GUIDE --> RC
    GUIDE --> LOG
    SCHED --> CACHE
    SCHED --> POOL
    POOL --> KT
    POOL --> DL
    POOL --> DT
    POOL --> LI
    KT --> WS
    DL --> WS
    DT --> WS
    LI --> WS
    RC --> WS
    WS --> SRC
    WS --> OUT
```

Replies travel back along the same path as hook output: added context after an edit, a blocked stop at the end of a turn.

| Layer | Source | Responsibility |
|---|---|---|
| Transport | `worker`, package `transport` | Loopback HTTP for Claude Code `http` hooks. A Unix socket for Codex `mcp_tool` hooks (through `bin/entangler-mcp`) and the CLI. JDK classes only. |
| Guidance | `worker`, packages `session` and `harness` | Per-session file state, which analyses to start and wait for, which findings to report, the event log. |
| Engine | `worker`, package `engine` | Scheduler, pool, result cache and store, one adapter per analyzer, repo checks, baseline slicing. |
| Workspace | `worker`, package `workspace` | Profiles, worktree discovery, classpaths from AGP lint models, analyzer and rule jar lookup. |
| Bridges | `bridge-ktlint`, `bridge-detekt`, `bridge-lint`, and `bridge-shared` compiled into the last two | Run inside each analyzer's class loader. Rules, suppression, config and baseline matching stay the analyzer's own code. |

Design rules:

- A result is a pure function of analyzer, rules, config, baseline, classpath, path and content. It is cached by content hash: 4,000 results in memory, 200,000 in SQLite as protokt messages, dropped 14 days after their last use.
- Analyzers receive content from the hook, so a proposed edit is analyzed before it is written.
- Each analyzer has its own class loader, so analyzers that embed different Kotlin compilers do not collide.
- One pool runs every analysis. A job someone is waiting on goes before one started ahead of need, and a new job goes to the thread that went idle most recently.
- A kept session forgets each request's files when the request ends, so its memory does not grow with use.
- A worktree's last repo-check run answers while git's view of the worktree is what it was when that run started: the commit, the index, and the size and modification time of every untracked file and every file that differs from the commit.
- Fail open: an error or a timeout produces no message and never fails a tool call.
- Analysis reads registered worktrees and writes only under `var/`. There are no git hooks.

## What It Runs

| Check | Runs here as | Inputs from the worktree |
|---|---|---|
| Spotless (ktlint) | The ktlint rule engine. A file is clean when ktlint reports nothing and formatting leaves it unchanged. | `.editorconfig`, `ktlint-rules.jar` |
| detekt | detekt's analyzer on an in-memory file, with settings and rules kept between requests | detekt configs and baseline, `detekt-rules.jar`, compose rules for compose modules |
| detekt with type resolution | The same, inside an Analysis API session kept per module classpath | The above, plus the module's classpath from its AGP lint model |
| Android lint | Lint's command-line flow on a one-file project, with the compiler environment kept per module classpath | `lint.xml` files and baseline, `lint-checks.jar`, lint options and classpath from the lint model |
| Repo checks | The repository's own check classes, a job per check, slowest first. A worktree's last run answers until git reports a change. | The `repo-checks` distribution |

Analyzer versions come from the worktree's version catalog. Rule jars and lint models come from the session's worktree when it has built them, else from the most recently built worktree of the same repository. A detekt config the profile names and the worktree's commit lacks is left out, as that commit's own build would not use it.

On 60 largeapp files from 60 modules, lint, detekt and detekt with type resolution were each compared with the tool's stock command-line entry point: 179 of 180 results were identical, and 119 of 120 on 40 of those files in a worktree whose commit predates one of the detekt configs. The other result in each differs by design: given one file, stock detekt sees a sealed class and its inheritor in different modules and reports a compiler error, which the bridge ignores. `bin/entangler detekt verify` and `bin/entangler lint verify` run both paths on every request and log any difference.

## Hook Flow

1. First event of a session: record what the repo checks report before the session changes anything, and warm the analyzers.
2. Read: analyze the file at low priority, so its results are cached before an edit.
3. Before an edit: keep the on-disk content as the file's starting content, compute the content the edit will produce (Claude Code), and start analyzing both.
4. After a tool call: analyze what is on disk (a cache hit when step 3 predicted it), wait up to 400 ms, and report findings that are new relative to the starting content and not yet reported. Slower results go out with a later reply.
5. Stop: ask git which files differ from the commit, which finds files changed through the shell. Re-analyze every changed file, take the repo checks' result and wait up to 20 s. Findings the session introduced block the stop once, with the list.

Lint findings are held back unless detekt with type resolution compiled the same content without errors, because lint cannot tell that its input did not compile.

`bin/entangler mode shadow` analyzes and logs without telling the agent anything. `bin/entangler report` summarizes the event log.

## Speed and Memory

Measured 2026-12-24 on an Apple M5 Max (18 cores, 128 GB) with JDK 27, in largeapp worktrees. A check is one file through all four analyzers. Every request carries content the worker has not seen, so nothing is answered from the cache. Session *i* checks file *i* of a list of ten files (not included) (81 to 596 lines). Alone, the ten files take 36, 17, 44, 22, 65, 9, 43, 13, 56 and 21 ms.

### File checks

Sessions sending their next check as soon as the last one returns (`bench/load.py`):

| Sessions | Checks/s | Wall p50 / p90 / p99 ms | Slowdown against alone, median / worst session | CPU cores | Resident MB |
|---|---|---|---|---|---|
| 1 | 28.5 | 35 / 37 / 42 | 0.97 / 0.97 | 2.6 | 2696 |
| 2 | 83.1 | 18 / 36 / 42 | 1.02 / 1.06 | 4.7 | 2549 |
| 4 | 112.2 | 30 / 57 / 85 | 1.35 / 1.47 | 8.8 | 2437 |
| 6 | 162.8 | 30 / 74 / 128 | 1.56 / 1.98 | 12.2 | 2615 |
| 8 | 204.5 | 29 / 91 / 133 | 1.68 / 2.14 | 15.5 | 2615 |
| 10 | 195.0 | 36 / 120 / 177 | 2.21 / 2.70 | 16.6 | 2804 |

Sessions pausing 0.5 to 1.5 s between checks (`bench/load.py --think-ms 1000`), by default and with `ENTANGLER_KEEP_WARM_SECONDS=30`:

| Sessions | Wall p50 / p90 / p99 ms | With one thread kept busy | CPU cores, default and kept busy |
|---|---|---|---|
| 2 | 35 / 56 / 62 | 26 / 42 / 62 | 0.2, 1.2 |
| 6 | 40 / 80 / 97 | 31 / 75 / 96 | 0.6, 1.5 |
| 10 | 49 / 81 / 95 | 45 / 85 / 101 | 1.0, 2.0 |

One file, by analyzer, back to back and after the worker has been idle (`bench/idle.py`):

| Idle before the check | Wall ms | ktlint | detekt | detekt with type resolution | lint |
|---|---|---|---|---|---|
| None | 32 | 9 | 7 | 30 | 32 |
| 1 s | 55 | 18 | 17 | 48 | 52 |
| 60 s | 59 | 18 | 17 | 48 | 54 |

Outside the analyzers a check costs about 30 µs: 7 µs to hand its four jobs to the pool, 4 µs to parse the hook event, 6 µs to hash the content, 10 µs to stamp a classpath and 1.4 µs for a result-store miss (`./gradlew :worker:benchmark`).

### End of a turn

| Stop | Wall p50 / p90 ms |
|---|---|
| The stop hook, worktree as the last repo-check run found it (`bench/turns.py`) | 471 / 476 |
| The stop hook, repo checks run | 1127 (one run) |
| Repo checks alone, 1 worktree (`bench/stops.py`) | 684 / 962 |
| Repo checks alone, 4 worktrees at once | 1959 / 2831 |
| Repo checks alone, 10 worktrees at once | 4399 / 7572 |

One stop's repo checks slow file checks in four other sessions from 27 / 53 ms to 40 / 85 ms (p50 / p90) while they run.

### What limits it

| Load | Limit |
|---|---|
| One session | The analyzers: lint 34 ms and detekt with type resolution 30 ms, side by side. |
| Many sessions back to back | Allocation. At 6 sessions a check uses 1.4 times the processor time it needs alone, and `bench/Cores.java` shows allocating threads on this machine keep 0.88 of their speed at 6 threads and 0.71 at 18. |
| Paced sessions | Cores that slowed down while idle. One thread kept busy buys back about a quarter of the median for a few sessions and nothing at ten, so it is off by default. |
| Stops | `git status`, 0.42 s in a largeapp worktree, then two checks that run `git grep` over the tree. |

### Memory

The heap limit is 2 GB. With 10 kept sessions per type-aware analyzer after the runs above: 1.3 GB of heap in use, 271 MB of metaspace, 2.4 to 2.8 GB resident. G1 starts marking at a fixed 70% of the heap, because the kept sessions hold the heap near its adaptive threshold and marking would otherwise run back to back.

## Benchmarks

Every number above comes from a script in `bench/`. They talk to the running worker over its socket and never write to a worktree.

| Script | Answers |
|---|---|
| `load.py <worktree>` | Throughput, latency, slowdown against alone, CPU and memory for 1 to 10 sessions, back to back or with `--think-ms` |
| `stops.py <worktree>...` | Repo checks for 1 to 10 sessions stopping at once, alone or with `--busy` sessions checking files |
| `turns.py <worktree>` | The stop hook end to end for a session that has edited a file |
| `idle.py <file>` | What a check costs after the worker has been idle |
| `latency.py <file>` | One session, per analyzer |
| `consistency.py <worktree>` | Whether analyses running at once give the same findings as each alone |
| `jvm.sh` | `load.py` under different JVM settings and pool sizes |
| `threads.py` | Cores in use per kind of thread, from a native sample |
| `rules.py <worktree>` | What each lint detector, detekt rule and ktlint rule costs per check, from a profile taken while sessions check files |
| `coverage.py <worktree>` | How each analyzer fares on a sample of files from every source set: OK, DEGRADED, SKIPPED, with the reasons |
| `slices.py <worktree> ...` | Whether the baseline slices on disk equal the full baselines' entries, byte for byte |
| `git.py <worktree>` | What the git commands behind a hook cost in a worktree |
| `profile.sh`, `jfr_tree.py`, `jfr_owners.py` | JFR call trees per analyzer, and time by the code that owns it |
| `profile.sh lock-start`, `locks.py` | Time threads spend blocked, by the code that was waiting |
| `Holders.java` | What keeps instances of a class alive, from a heap dump |
| `Cores.java`, `Ramp.java`, `pulse.py` | The machine alone: per-thread speed with N threads busy, and speed after idle |
| `./gradlew :worker:benchmark` | JMH: pool handoff, result store, baseline slices, file facts, version catalog, hook parsing |

## Use

Requirements: macOS, JDK 27 (25 or 21 also start, and `status` warns when the worker's JDK differs from the repository's build JDK), access to the artifact repository, and one built worktree of the repository. A module gets type-aware analysis once some worktree has generated its lint model and compiled it.

```sh
bin/entangler build                                  # worker, bridges and analyzer jars
bin/entangler register <main checkout> largeapp   # serve this repository and its worktrees
bin/entangler status                                 # worker, pool, analyzers and rule jars found
bin/entangler check <file>...                        # run every analyzer on these files now
bin/entangler repo-check <worktree> [reuse]          # run the repo checks now, or with reuse answer as a stop would
bin/entangler install <main checkout> claude codex   # point the harnesses at the worker
bin/entangler mode on|shadow|off
bin/entangler report
bin/entangler uninstall <main checkout>
bin/entangler stop
```

`install` writes hook handlers to `.claude/settings.local.json` and `.codex/hooks.json` in the main checkout and an MCP server entry to `.codex/config.toml` in each worktree. `uninstall` removes exactly those entries.

Any command starts the worker when it is not running. Its state lives under `var/`: registered repositories, analyzer jars, the result store, logs and the token that Claude Code hook URLs carry.

Settings are environment variables read when the worker starts:

| Variable | Default | Meaning |
|---|---|---|
| `ENTANGLER_THREADS` | A third more than the cores, at most 32 | Analyses at once |
| `ENTANGLER_REPO_CHECK_THREADS` | 8 | Repo checks at once |
| `ENTANGLER_HEAP` | `2g` | Heap limit |
| `ENTANGLER_SESSIONS` | 12 | Kept sessions per type-aware analyzer |
| `ENTANGLER_SESSION_IDLE_MINUTES` | 30 | When an unused kept session is closed |
| `ENTANGLER_RESULT_DAYS` | 14 | When an unused result leaves the store |
| `ENTANGLER_EDIT_WAIT_MS` | 400 | How long a reply after an edit waits for analyses |
| `ENTANGLER_STOP_WAIT_MS` | 20000 | How long a stop waits |
| `ENTANGLER_KEEP_WARM_SECONDS` | 0 | Keep one thread busy this long after each hook event |
| `ENTANGLER_IDLE_MINUTES` | 120 | When an unused worker exits |
| `ENTANGLER_GC`, `ENTANGLER_JAVA_OPTS`, `ENTANGLER_JAVA` | | Collector flags, extra JVM flags, the `java` to run |

## Limits

- Type-aware analyzers cover `main` and unit-test source sets. `testFixtures` and `androidTest` source sets, and dependencies on another module's test fixtures, are not resolved yet.
- A file that does not compile against the last built classpath yields no type-aware findings. An edit that depends on another file changed in the same session is in this group, because analyzers do not receive the session's other changed files yet.
- A kept session does not notice class outputs rebuilt on disk until the module's lint model changes.
- Lint analyzes a one-file copy of the module, so a check that reads the module directory itself sees only that file. largeapp's `a custom check` reads `src/testFixtures` this way and cannot fire here.
- Repo checks that list files through git do not see a file the session created and has not added.
- A file that already differed from the commit when a session started counts as the session's from its first stop on.
- Java sources go through lint's stock entry point.
- XML resources, PR size, dependency and feature-flag checks, compile errors and test failures are not covered.
- That analyses running at once do not disturb each other is tested (`bench/consistency.py`), not proven.
- Configs, baselines and jars are re-read at most once a second.
- Four of the caches a kept session clears between requests are reached by private field name. A version that renames one is reported once in `var/log/worker.out`, and that cache then waits for the JVM to drop it.
- The event log records what fired. Scoring it against PR build results is not built.
