# Performance record

Measurements and optimization history. See [Tools](#tools) for the `bench` commands.

## Current numbers

Measurements used an Apple M5 Max with 18 cores and 128 GB, connected to wall power, running Amazon Corretto 27.0.1.1 and build `5323c98`. The large project is an Android repository of about 1,000 modules and about 60,000 tracked files. The small project has 7 modules. Each table uses a freshly started worker.

### Hooks as Claude Code sends them

`bench hooks <worktree> --harness claude` replays 24 sessions, each editing one file. It measures the last 12 sessions, using modules the worker has already processed. Every event follows a 2 s pause, except the response to an edit, which follows the edit immediately. Session start and prompt run the launcher in a shell, as Claude Code does, and the other events are HTTP requests.

| Hook | Response time (p50 / p90) | Inside the worker (p50) |
|---|---|---|
| Session start | 83.1 / 101.2 ms | 16.6 ms |
| Prompt | 70.4 / 84.7 ms | 0.2 ms |
| Read | 6.2 / 9.9 ms | 3.2 ms |
| Before an edit | 6.4 / 8.8 ms | 3.3 ms |
| After an edit | 93.5 / 201.6 ms | 91.0 ms |
| Before a shell command | 3.3 / 4.0 ms | 0.5 ms |
| After a shell command | 2.8 / 3.6 ms | 0.3 ms |
| Before a shell command that runs Gradle's analyzer tasks | 241.1 / 249.0 ms | 239.2 ms |
| Stop | 6.4 / 7.9 ms | 3.6 ms |
| After a tool call the worker cannot follow | 3.2 / 3.6 ms | 0.3 ms |
| Stop after such a call | 195.2 / 204.0 ms | 193.3 ms |

Each session includes two stops. At the first stop, the worker has already scanned the checkout after a shell command. The second stop follows a tool call the worker cannot track, a search in this benchmark, so the worker scans the checkout again with one `git status`.

With `--skip 1`, each measured session uses a module the worker has not processed. The read took 34.6 / 51.1 ms and the response to an edit 103.5 / 218.9 ms. During the read hook, the worker reads the module's classpath and builds its compiler sessions.

In a session outside any checkout, where the worker has nothing to do, session start took 74.3 ms, prompt 69.5 ms and an HTTP hook 1.3 to 3.4 ms. That is the transport alone.

### Hooks as Codex sends them

`bench hooks <worktree> --harness codex` replays the same sessions using Codex's transports: session start through a login shell, everything else over one persistent MCP connection. Codex has no read hook. It reports only shell commands and patches to the worker, so the worker scans the checkout at every stop.

| Hook | Response time (p50 / p90) | Inside the worker (p50) |
|---|---|---|
| Session start | 155.6 / 165.0 ms | 14.5 ms |
| Prompt | 2.6 / 2.8 ms | 0.3 ms |
| Before an edit | 5.3 / 6.4 ms | 3.6 ms |
| After an edit | 81.9 / 185.8 ms | 81.2 ms |
| Before a shell command | 2.5 / 2.8 ms | 0.6 ms |
| After a shell command | 1.7 / 2.5 ms | 0.4 ms |
| Before a shell command that runs Gradle's analyzer tasks | 245.6 / 249.8 ms | 244.6 ms |
| Stop | 196.2 / 198.9 ms | 195.2 ms |

With nothing to do, session start took 141.3 ms and an MCP hook 0.8 to 2.2 ms.

### Analyzers by kind of file

`bench analyzers --warm-up 2` sends content the worker has not seen. The worker loads the analyzer or builds a compiler session on the file's first check. After two more checks of each file and the worker's own warm-up, the benchmark measures checks four through nine with a 2 s pause before each check. These pauses reflect session traffic: in 226 local transcripts, 99% of edits came more than a second after the previous event. The last column measures response times after 30 more back-to-back checks of each file, the default for `bench analyzers`.

| Project, kind of file | Analyzer | First check | Response time (p50 / p90) | After 30 more checks (p50 / p90) |
|---|---|---|---|---|
| Large project (1000 modules), `.kt`, 12 files | Spotless (ktlint) | 13 ms | 20.3 / 45.4 ms | 19.3 / 41.8 ms |
| Large project (1000 modules), `.kt`, 12 files | detekt | 17 ms | 21.3 / 44.8 ms | 21.3 / 44.4 ms |
| Large project (1000 modules), `.kt`, 12 files | detekt with type resolution | 384 ms | 51.3 / 115.6 ms | 43.7 / 90.4 ms |
| Large project (1000 modules), `.kt`, 12 files | Android lint | 556 ms | 65.8 / 129.7 ms | 56.7 / 102.7 ms |
| Small project, `.kt`, 2 files | Spotless (ktlint) | 69 ms | 70.3 / 88.7 ms | 74.6 / 93.0 ms |
| Small project, `.kts`, 2 files | Spotless (ktlint) | 6 ms | 8.1 / 20.1 ms | 14.1 / 23.9 ms |
| Small project, `.toml`, 1 file | Spotless | 3 ms | 0.6 / 0.8 ms | 0.6 / 0.6 ms |
| Small project, `.proto`, 1 file | Spotless (buf format) | 309 ms | 62.3 / 64.8 ms | 61.0 / 63.2 ms |
| Small project, `.proto`, 1 file | buf lint | 313 ms | 71.7 / 75.2 ms | 71.6 / 74.7 ms |

The small project's two Kotlin files have 745 and 399 lines; the large project's have 81 to 596, with a median of 121. buf starts a process per run.

### Sources read beside a file

The tool halves of detekt with type resolution and lint were called alone, in one JVM with the worker's heap settings. They analyzed a 210-line file that uses 12 of 400 generated Kotlin files, each 396 lines and 17 KB and each referencing two others, against the compiled classes of all 400, with the first *n* files also supplied as source. Other work kept the machine's one-minute load between 16 and 30, and rounds that began or ended above 30 were dropped. Times are the median and range of five to nine rounds. A round's warm time is the median of seven checks in one kept session, and its first check is the one that builds the session.

| Files supplied | detekt with type resolution, warm ms | First check ms | Allocated MB | Lint, warm ms | First check ms | Allocated MB |
|---|---|---|---|---|---|---|
| 0 | 66 (48 to 177) | 440 (222 to 1057) | 26 | 118 (36 to 242) | 516 (161 to 1522) | 50 |
| 8 | 98 (66 to 215) | 290 (217 to 859) | 52 | 183 (74 to 458) | 558 (202 to 1181) | 93 |
| 24 | 135 (107 to 197) | 520 (225 to 1105) | 73 | 310 (98 to 399) | 507 (235 to 2037) | 126 |
| 48 | 146 (105 to 247) | 329 (253 to 973) | 83 | 216 (114 to 614) | 509 (242 to 3857) | 126 |
| 96 | 159 (121 to 314) | 398 (258 to 1557) | 104 | 322 (137 to 465) | 476 (267 to 1321) | 147 |
| 200 | 289 (185 to 585) | 621 (402 to 1668) | 148 | 464 (207 to 741) | 751 (330 to 1517) | 205 |
| 400 | 381 (284 to 716) | 725 (461 to 1317) | 234 | 961 (315 to 1028) | 780 (448 to 1795) | 284 |

- A supplied file the analyzed file does not use costs about 1 ms and 0.5 MB of allocation in either analyzer. With 102-line files of 3.4 KB it allocates 0.25 MB.
- A supplied file whose members the analyzed file calls costs more, because the compiler resolves their bodies where the classes gave it their types. A 1,378-line file that calls into all 400 files, with the first *n* supplied, at load 19 to 30:

| Files supplied | detekt with type resolution, warm ms | Allocated MB | Lint, warm ms | Allocated MB |
|---|---|---|---|---|
| 0 | 378 (239 to 582) | 154 | 366 (344 to 388) | 476 |
| 24 | 517 (376 to 533) | 235 | 593 (496 to 690) | 534 |
| 48 | 674 (501 to 846) | 315 | 871 (849 to 893) | 644 |
| 96 | 1387 (786 to 1988) | 481 | 1413, one round | 973 |

- detekt's compile check alone took 129 ms (85 to 185) with 96 files supplied and 28 ms with none. A file with an unresolved name, which is compiled a second time without the supplied files, took 160 ms (104 to 263) and 26 ms.
- A kept session held 36 to 38 MB for detekt and 31 to 32 MB for lint after a check at every *n*: the supplied files are dropped with the request. With a 512 MB heap, 400 files took 476 ms in detekt and 647 ms in lint.
- Every supplied file also had compiled classes on the classpath, and no check reported a compiler error.
- In the worker, reading 96 such files took 8 to 38 ms, hashing them into the result's key 1 to 3 ms and finding the names they declare 5 to 11 ms, at load 20 to 33. The worker keeps the names by file and reads the contents on every check, cached or not.

The worker supplies at most 96 files. Against 24, that is about 25 ms more in detekt when the analyzed file uses few of them, and about a second more in either analyzer when it calls into all of them.

### Git commands behind the hooks

`bench git <worktree>` runs each command seven times, each after a 0.5 s pause. Ten unmeasured runs of `git --version` come first.

| Command, and when the worker runs it | Median | Fastest | Slowest |
|---|---|---|---|
| Version, to measure git startup cost | 20 ms | 8 ms | 23 ms |
| Current commit, when the worker first encounters a checkout | 23 ms | 9 ms | 23 ms |
| Status, after a shell command and at a stop | 199 ms | 189 ms | 201 ms |
| Committed contents of 20 files changed by a shell command | 33 ms | 22 ms | 46 ms |
| HEAD history, after a commit in the checkout | 28 ms | 21 ms | 31 ms |
| Merge base with the default branch, when a command requests Gradle analyzer tasks | 32 ms | 15 ms | 33 ms |
| Branch diff, when a command requests Gradle analyzer tasks | 29 ms | 13 ms | 30 ms |
| Builds in the worktree, once a minute | 41 ms | 18 ms | 44 ms |
| The root build's logic files, once a minute | 53 ms | 49 ms | 55 ms |

The worktree had `core.untrackedCache` on and `core.fsmonitor` off.

### Where the time goes

From 1 ms samples of the worker on build `18087ae` (`bench/profile.sh`).

| Workload | Finding |
|---|---|
| Twelve files checked with 2 s pauses, after the worker's own warm-up | 99.8% of the samples on analysis threads are inside the analyzers: lint 38.8%, detekt with type resolution 35.3%, detekt 13.1%, Spotless 11.9%. Lint's detectors are 89.6% of lint. Compiler diagnostics are 63.8% of detekt with type resolution and its rules 29.7% |
| The hooks of 24 Claude Code sessions | Of 447 samples on hook-handling threads, 143 involve starting a git process. The worker's own handling of an event is too short to show |

### After a stretch without edits

`bench idle <the 12 files> --gaps 0,1200 --rounds 1 --settle 0 --hooks 10` checks the 12 files, 2 s apart, before and after a 20-minute interval. During that interval, the worker receives only shell-command events, every 10 s.

| Checks | Spotless (ktlint) | detekt | detekt with type resolution | Android lint | Retained compiled code |
|---|---|---|---|---|---|
| Before | 15.6 / 35.7 ms | 16.3 / 34.3 ms | 43.3 / 118.4 ms | 78.4 / 160.9 ms | 148 MB |
| After the 20 minutes | 16.7 / 37.2 ms | 18.9 / 35.6 ms | 60.5 / 136.1 ms | 115.4 / 182.4 ms | 150 MB |
| After the 20 minutes, with the timer the launcher set until `c40bf80` | 29.1 / 52.7 ms | 25.5 / 65.7 ms | 215.7 / 710.2 ms | 278.5 / 756.2 ms | 5 MB |

### Sync and update

| Operation | Time |
|---|---|
| Sync of the large project's root build, about 1,000 modules | 17 s, or 4 s when Gradle reuses its configuration cache |
| Sync of each of its included builds | 1 s to 4 s |
| Update downtime | 0.95 s: stop 0.61 s, swap 0.001 s, start 0.34 s |

## Earlier measurements

These are earlier builds. Rows named ktlint measured the ktlint analyzer that Spotless replaced.

### Load

Session *i* checks file *i* of a list of twelve of the large project's files, 81 to 596 lines. Checked alone, the first ten took 36, 17, 44, 22, 65, 9, 43, 13, 56 and 21 ms. This measurement predates setting the initial heap size to its limit.

Sessions sending their next check as soon as the last one returns (`bench load`):

| Sessions | Checks/s | Wall p50 / p90 / p99 ms | Slowdown against alone, median / worst session | CPU cores | Resident MB |
|---|---|---|---|---|---|
| 1 | 28.5 | 35 / 37 / 42 | 0.97 / 0.97 | 2.6 | 2696 |
| 2 | 83.1 | 18 / 36 / 42 | 1.02 / 1.06 | 4.7 | 2549 |
| 4 | 112.2 | 30 / 57 / 85 | 1.35 / 1.47 | 8.8 | 2437 |
| 6 | 162.8 | 30 / 74 / 128 | 1.56 / 1.98 | 12.2 | 2615 |
| 8 | 204.5 | 29 / 91 / 133 | 1.68 / 2.14 | 15.5 | 2615 |
| 10 | 195.0 | 36 / 120 / 177 | 2.21 / 2.70 | 16.6 | 2804 |

`e02949d` matched within run-to-run noise: 28.1, 81.4, 114.0, 156.9, 192.8 and 193.4 checks/s; wall p50 / p90 / p99: 35/37/42, 19/37/42, 28/56/85, 31/83/126, 30/96/139 and 37/119/174 ms.

One file, by analyzer, back to back and after the worker has been idle (`bench idle`):

| Idle before the check | Wall ms | ktlint | detekt | detekt with type resolution | lint |
|---|---|---|---|---|---|
| None | 32 | 9 | 7 | 30 | 32 |
| 1 s | 55 | 18 | 17 | 48 | 52 |
| 60 s | 59 | 18 | 17 | 48 | 54 |

### Memory and collection

The earlier load runs used 3.0 to 3.2 GB resident memory, a 2 GB heap and 240 to 280 MB of metaspace. This table predates setting the initial heap size to its limit.

| Measure | Value |
|---|---|
| Heap limit | 2 GB |
| Heap used with 10 cached sessions per type-aware analyzer | 1.3 GB |
| Metaspace | 271 MB |
| Resident memory | 2.4 to 2.8 GB |
| G1 region size; old; humongous | 1 MB; 792 MB; 41 MB |
| Code cache | 120 MB of 245 MB, never full |
| One session, 40 s | 136 young collections, 276 ms total pause, longest 2.8 ms |
| Ten sessions | 356 young collections, 1,492 ms total pause, longest 5.8 ms |

### Coverage by source set

`bench coverage` on 120 files per source set in one worktree, before Spotless replaced the ktlint analyzer:

| Source set | Lint | Detekt with type resolution |
|---|---|---|
| `main` | 107 OK, 13 skipped | 103 OK, 4 degraded, 13 skipped |
| `test` | 101 OK, 19 skipped | 81 OK, 20 degraded, 19 skipped |
| `testFixtures` | 115 OK, 5 skipped | 115 OK, 5 skipped |
| `androidTest` | 86 OK, 34 skipped | 18 OK, 68 degraded, 34 skipped |

A degraded file used a sibling source file that had not been compiled. A skipped file had no built lint model.

### What limits a check

| Workload | Limit |
|---|---|
| One session with cached sessions | Analyzer work, chiefly lint |
| Many sessions back to back | Allocation: at 6 sessions a check used 1.4 times its processor time alone; allocating threads retained 0.88 of their speed at 6 threads and 0.71 at 18. |
| Paced sessions | Cores slowing during idle gaps |
| New compiler sessions | Classpath setup and first resolution |
| Stop | `git status` |

## Earlier profiles

Six hours of worker metrics, 220,000 checks and up to ten concurrent sessions, before the dependency-jar change:

| Series | p50 ms | p90 ms | p99 ms |
|---|---|---|---|
| lint, cached session | 34.6 | 100.9 | 207.9 |
| detekt with type resolution, cached session | 18.4 | 71.7 | 148.5 |
| detekt | 5.7 | 18.0 | 39.9 |
| ktlint | 6.0 | 19.1 | 41.5 |
| lint, new session | 278.5 | 1,024 | 1,441.8 |
| detekt with type resolution, new session | 235.5 | 864.3 | 1,294.3 |
| Stop hook | 199.7 | 202.8 | |
| `git status` inside stop | 196.6 | 201.7 | |

Profile terms: PSI is the parsed tree; UAST is lint's language-independent tree; FIR is Kotlin's front-end representation; K2 is its resolving front end.

Outside analyzers, a check cost about 20 µs: hook parsing 4 µs, content hashing 6 µs and classpath stamping 10 µs (`./gradlew :worker:benchmark`). Worker locks together cost about 8 µs of waiting per check at ten sessions.

### Where analysis time went

One session rotating through 12 files, by share of the samples on analysis threads: lint 41.0%, detekt with type resolution 34.5%, ktlint 12.0%, detekt 11.9%, outside the analyzers 0.7%.

### Lint

| Own share | Work on the profiled build |
|---|---|
| 45% | First `resolveToCall` K2 resolution is 27% of lint, plus UAST traversals and about 6% setup per run: project descriptor, 600 file stats, `lint.xml`, detectors and report. |

### Detekt

| Mode | Own share | Work on the profiled build |
|---|---|---|
| Syntax | 60% | About 100 rules each walk the PSI tree: `treeElementToPsi` 15%, `KtTreeVisitorVoid.visitElement` 12%, `acceptChildren` 9%, `getFirstChild` 8%, `KtElementImplStub.accept` 6%, `getNextSibling` 4%. |
| Type resolution | 10.5%, compiler diagnostics 51% | K2 body resolution 35% of detekt with type resolution, compiler checkers 20%, rules 44% (`NestedScopeFunctions` about 10%). |

### Ktlint

| Own share | Work on the profiled build |
|---|---|
| 77% | Each rule walks every node. Walking is 58% of ktlint: recursion 27%, `TreeElement.getStartOffset` 14%, suppression 6.5%, child arrays (`getChildren`, `countChildren`) 11%. |

### New compiler sessions

Before dependency jars, new-session medians were detekt with type resolution 130.8 ms and lint 153.4 ms, versus 18 and 35 ms with cached sessions. Analysis samples: lint run 41.9%, detekt run 35.2%, detekt setup 10.3%, lint setup 6.5%.

| Phase | Work within that phase |
|---|---|
| Build detekt session | Add classpath roots 53.7%: read `.kotlin_module` 21.2%, list directories 32%; standalone stub index 11.2%, config validation 5.5%, default YAML 5.2% |
| Build lint environment | Add roots 75.7%, with 47.7% listing directories |
| First detekt with type resolution run | Directory listing 24.6%, FIR resolution 24.5%, class files to Java classes 15.9%, files and jars 15.8%, Kotlin metadata 12.7% |
| First lint run | Directory listing 23.0%, files and jars 19.7%, binary Java 15.2%, FIR 13.5%, deserialization 10.4% |

Across 60 modules, classpaths had a median of about 280 jar roots and 300 dependency class directories, with up to about 1,500 directories. Up-to-date build jars existed for nearly all Android jars and all JVM jars.

One thread, 60 files from 60 modules, 12 cached sessions, 45 s after a 75 s warm-up, fresh worker per row (`bench cycle`):

| Dependency roots | Checks in 45 s | Wall p50 | Detekt with type resolution median | Lint median | Files whose median exceeded 400 ms |
|---|---|---|---|---|---|
| Class directories | 264 | 141 ms | 119.8 ms | 140.0 ms | Lint 7, detekt with type resolution 1 |
| Existing build jars | 438 | 81 ms | 63.2 ms | 80.5 ms | 0 |

The build that committed the change measured 464 checks, 79 ms, 59.8 ms and 78.7 ms on the same workload.

Directory-listing samples fell 25.0% to 3.6%; `JvmPackagePartProvider.addRoots` 23.5% to 20.0%; jar I/O rose 7.9% to 19.9%. `ZipFile.<init>` took about 13%: `ZipHandler` kept 20 jars open for about 580 classpath jars.

On 302 files, every analyzer's outcome and findings were the same with jars as with class directories. All 60 files stayed within that run's 400 ms edit budget.

For cached sessions, rotating through 12 files measured 845 and 861 checks in 40 s with jars (41 and 42 ms) against 821 with directories (42 ms), on fresh workers.

Reading about 900 file timestamps cost 1.2 µs each while busy and 7 to 10 µs after a 1.2 s pause. The worker now [refreshes classpaths in the background](../worker/README.md#workspace-workspace).

### After idle

A fixed chunk of arithmetic, run after 1.2 s idle, took 557 µs when another thread was busy the whole time, 1,016 to 1,295 µs when that thread was busy from 50% down to 1% of the time, and 1,008 to 1,337 µs with no busy thread.

### Worker warm-up

One session rotating through 12 files, before the heap change:

| Checks since worker start | Wall p50 | Lint | Detekt with type resolution |
|---|---|---|---|
| 1 to 12 | 476 ms | 439 | 335 |
| 13 to 24 | 98 ms | 96 | 61 |
| 25 to 48 | 78 ms | 77 | 45 |
| 49 to 96 | 69 ms | 68 | 32 |
| 97 to 192 | 58 ms | 57 | 27 |
| 193 to 384 | 48 ms | 47 | 22 |
| 385 to 768 | 45 ms | 45 | 19 |
| 769 to 1,536 | 42 ms | 42 | 18 |
| 1,537 to 3,072 | 40 ms | 40 | 17 |
| 3,073 to 6,144 | 39 ms | 39 | 16 |

With the heap at its limit, the first seven windows measured 468, 97, 79, 61, 48, 38 and 33 ms. The worker did not warm itself up then. It now repeats each analyzer's first run in the background: see the [optimization record](#made-checks-hooks-and-updates-faster).

### Heap size at start

One session, 40 s measured after 90 s of the same work, fresh worker per row unless noted:

| Setting | Checks in 40 s | Wall p50 | Lint | Young collections, concurrent cycles | Resident |
|---|---|---|---|---|---|
| Old default: at most 30% free, marking at 70% full | 876 | 40 ms | 39.1 | 164, 6 | |
| Same worker right after 30 s of ten sessions | 1,031 | 27 ms | 26.9 | Not counted | |
| Same worker after 60 s idle | 969 | 38 ms | 37.7 | Not counted | |
| One thread busy (`ENTANGLER_KEEP_WARM_SECONDS=30`, since removed) | 883 | 41 ms | 40.6 | 116, 2 | |
| Young generation floor of 40% | 867 | 41 ms | 40.5 | 162, 14 | |
| Heap kept 35 to 50% free | 860 | 40 ms | 39.3 | 150, 12 | 2.2 GB |
| `-Xms2g`, the default then, no free-ratio flags | 983 and 999 | 28 ms | 27.5 | 54, 0 | 3.0 to 3.1 GB |
| Default plus `-XX:+AlwaysPreTouch` | 997 | 28 ms | 27.2 | 54, 0 | 2.2 GB at start, 3.0 GB |
| ZGC, 2 GB | 716 | 50 ms | 49.3 | Cycles ran without pause | 3.1 GB |

Ten sessions for 30 s: 3,272 and 2,809 checks with the default, 3,286 with pretouch, 1,362 with ZGC at 2 GB. ZGC at 3 GB was not measured on this build. Worker start to ready is 0.47 s, or 0.65 s with pretouch. Pretouch was not adopted.

Every row here used a 2 GB heap and a fixed marking threshold of 70%. The default is now 4 GB to fit compiler sessions for several agent sessions. This change addressed memory capacity; its effect on speed was not measured. Marking now starts at 2.8 GB instead of 1.4 GB.

## Rule costs

Earlier build, ten sessions:

| Analyzer | Median | Leading owners |
|---|---|---|
| Lint | 42 ms | Itself 44.6%, annotation checks 11.7%, `ApiDetector` 8.1%, `ExperimentalDetector` 6.6%, project check 1 2.7%, project check 3 2.3% |
| Detekt with type resolution | 22 ms | Diagnostics 50.8%, itself 10.5%, `NestedScopeFunctions` 9.7%, `UnreachableCode` 6.8%, `UnusedImport` 4.9%, `UnusedPrivateProperty` 3.7% |
| Detekt | 6 ms | Itself 60.2%, `DeprecatedBlockTag` 5.0%, `LargeClass` 3.3% |

The detailed tables below are from the build before that one.

```sh
bench rules <worktree> [--sessions 10] [--seconds 30] [--rows 20]
```

JFR profiles the worker at one sample a millisecond. The benchmark attributes each sample to the first rule on its stack, including time in calls from that rule. This includes type resolution initiated by the rule. To estimate milliseconds per check, it multiplies the rule's share of samples by the analyzer's median.

10 sessions, 30 s, 171.0 checks/s, wall p50 / p90 / p99 41 / 135 / 203 ms, 62402 samples on analysis threads

### lint: 40 ms per check, 30709 samples

| Rule | Share | ms per check |
|---|---|---|
| (the analyzer itself) | 51.7% | 20.67 |
| (annotation checks) | 11.5% | 4.61 |
| ApiDetector | 8.7% | 3.49 |
| (project check 1) | 3.6% | 1.42 |
| (project check 2) | 2.4% | 0.97 |
| (project check 3) | 2.0% | 0.81 |
| (project check 4) | 1.6% | 0.65 |
| ExifInterfaceDetector | 1.4% | 0.54 |
| (project check 5) | 1.3% | 0.51 |
| (project check 6) | 1.2% | 0.49 |
| WrongImportDetector | 1.2% | 0.48 |
| (project check 7) | 1.1% | 0.44 |
| (project check 8) | 1.0% | 0.41 |
| (project check 9) | 1.0% | 0.39 |
| RecyclerViewDetector | 0.9% | 0.35 |
| (project check 10) | 0.8% | 0.32 |
| (96 more) | 8.6% | 3.44 |

### detekt with type resolution: 20 ms per check, 19739 samples

| Rule | Share | ms per check |
|---|---|---|
| (compiler diagnostics, for the compile check) | 51.4% | 10.27 |
| (the analyzer itself) | 10.5% | 2.09 |
| NestedScopeFunctions | 9.8% | 1.97 |
| UnreachableCode | 6.9% | 1.37 |
| UnusedImport | 4.6% | 0.92 |
| UnusedPrivateProperty | 3.3% | 0.67 |
| UnnecessaryFullyQualifiedName | 1.9% | 0.38 |
| UnusedVariable | 1.5% | 0.30 |
| IgnoredReturnValue | 1.4% | 0.29 |
| UnusedPrivateFunction | 0.9% | 0.18 |
| NoNameShadowing | 0.8% | 0.16 |
| UnnecessaryLet | 0.7% | 0.14 |
| VarCouldBeVal | 0.7% | 0.14 |
| ArrayPrimitive | 0.7% | 0.14 |
| HasPlatformType | 0.6% | 0.12 |
| NamedArguments | 0.5% | 0.09 |
| (37 more) | 3.8% | 0.77 |

### detekt: 6 ms per check, 5398 samples

| Rule | Share | ms per check |
|---|---|---|
| (the analyzer itself) | 60.8% | 3.65 |
| DeprecatedBlockTag | 4.5% | 0.27 |
| LargeClass | 3.7% | 0.22 |
| LongMethod | 2.7% | 0.16 |
| UnusedPrivateClass | 2.1% | 0.13 |
| ForbiddenComment | 1.4% | 0.08 |
| EndOfSentenceFormat | 1.3% | 0.08 |
| ReturnCount | 1.1% | 0.06 |
| StringLiteralDuplication | 0.9% | 0.05 |
| ForbiddenSuppress | 0.9% | 0.05 |
| CognitiveComplexMethod | 0.8% | 0.05 |
| EmptyClassBlock | 0.8% | 0.05 |
| (a custom rule of the project) | 0.8% | 0.05 |
| ProtectedMemberInFinalClass | 0.8% | 0.05 |
| IteratorHasNextCallsNextMethod | 0.8% | 0.05 |
| UselessPostfixExpression | 0.7% | 0.04 |
| (68 more) | 16.0% | 0.96 |

### ktlint: 6 ms per check, 5692 samples

| Rule | Share | ms per check |
|---|---|---|
| (the analyzer itself) | 76.7% | 4.60 |
| NoUnusedImportsRule | 2.7% | 0.16 |
| IndentationRule | 2.5% | 0.15 |
| ArgumentListWrappingRule | 1.6% | 0.10 |
| NoTrailingSpacesRule | 1.2% | 0.07 |
| ImportOrderingRule | 1.2% | 0.07 |
| StandardRuleSetProvider | 1.2% | 0.07 |
| ValueParameterCommentRule | 1.0% | 0.06 |
| ValueArgumentCommentRule | 0.8% | 0.05 |
| TypeParameterCommentRule | 0.8% | 0.05 |
| TypeArgumentCommentRule | 0.7% | 0.04 |
| ParameterListWrappingRule | 0.7% | 0.04 |
| SpacingAroundCurlyRule | 0.7% | 0.04 |
| BinaryExpressionWrappingRule | 0.6% | 0.04 |
| SpacingAroundDotRule | 0.6% | 0.03 |
| WrappingRule | 0.5% | 0.03 |
| (63 more) | 6.5% | 0.39 |

## Optimization record

Oldest first within each group. Each row describes its experiment's build, including defaults and storage since replaced. Rows do not share a baseline; a row without a commit was not committed on its own.

### Made checks, hooks and updates faster

| Attempt | Why | Result | Commit |
|---|---|---|---|
| Keep detekt compiler sessions and analyze in-memory files | Real classpath setup cost 236 ms warm with 196 jars, 422 ms with 779 | The later JDK 27 profile measured detekt with type resolution at 32 ms. Stock comparisons checked findings with and without baselines. | `537990e` |
| Keep lint's compiler environment | Re-resolving libraries took about 70 to 80% of warm lint time | Reuse the compiler environment instead of rebuilding it on every run, as stock lint does. Before that, the JDK 27 profile was 188 ms p50. Not measured on its own afterwards. | `537990e` |
| Slice repository baselines per file | Both tools require a baseline path; repository baselines are large | Each file gets a slice of the baseline. Not measured on its own. | `537990e` |
| Shared analysis pool with lanes | One thread per analyzer serialized unrelated sessions | Ten back-to-back sessions went from 3.7 to about 100 checks/s. | `e992b1d` |
| Share cached sessions across worktrees by rules, configuration and classpath | Equivalent worktrees can reuse compiler state | Kept, as part of the shared-pool rewrite. Not measured on its own. | `e992b1d` |
| Share detekt loaders and memoize file facts | Repeated planning and loaders added work and metaspace | Combined rewrite: planning 2.36 to 0.26 ms, metaspace 273 to 211 MB, wall p50 70 to 62 ms. | `e992b1d` |
| Ktlint format once, lint positions only if content changes | Avoid repeating work on clean files | Ktlint 18.5 to 9.8 ms in the combined rewrite. | `e992b1d` |
| Clear each request's compiler caches | Soft references retained every request file and syntax tree | Reachable request files 2,108 to none; live heap about 1.35 GB to 783 MB. Ten sessions 106 to 116 checks/s, pauses 8.6% to 3.3%, p99 247 to 182 ms; one-session p50 38 to 34 ms. Lint also loads the file once per run. | `ac7be2d` |
| Size analysis pool above core count | Twelve threads queued short work behind long jobs | 12 to 24 threads: ten-session throughput 116 to 170 checks/s; worst slowdown 5.8 to 2.9 times alone. The default then was four thirds of cores, capped at 32. | `9f88e22` |
| Fixed G1 marking threshold and common pool of 2 | Concurrent marking used 1.67 cores and cache upkeep 0.95 at six sessions | Six-session throughput 158 to 181 checks/s, ten 167 to 200; lone p50 / p90 / p99 34 / 41 / 56 to 32 / 35 / 41 ms; ten-session resident 3.0 to 2.7 GB. | `0647b85` |
| Cheaper git tree state | A full scan for untracked files cost 2.1 s | Status fell to 0.42 s by requesting whole untracked directories from git's cache, then listing their contents. | `0660b62`, `8d11e47` |
| Batch committed content reads | One `git show` per shell-changed file paid object lookup each time | Forty files had cost 12 s of the stop's 20 s budget; one `cat-file --batch` replaces those processes. | `c26d118` |
| Geometric git repack and git upgrade | Thousands of packs made every object-opening command slow | Status 424 to 162 ms; unchanged stop 449 / 468 to 200 / 203 ms, first-event edit 330 / 350 to 17 / 45 ms. Git upgraded to 2.98.0. | |
| Caffeine result cache, memo and sessions | Replace handwritten caches and coalesce in-flight work | In-memory lookup at ten threads 0.623 to 0.026 µs; one thread 0.008 to 0.037 µs. Expired entries now leave without being read again. No measurable change to a whole check. | `d98edfc` |
| Concurrent loader cache and borrowed SQLite read connections | Lock profile found jar stamping under a shared lock and one queued JDBC reader | Across 7,165 checks, loader waits were 436 ms, worst 10.9 ms; SQLite 140 ms, worst 13.2 ms. Both disappeared; all monitor waits 1,308 to 568 ms, worst 19.3 to 8.4 ms. | `09b4190` |
| Stream baseline slices and search bytes | Avoid ISO-8859-1 string round trips and per-entry copies | New slice 444 to 154 µs; no-entry slice 444 to 0.043 µs. First detekt slice 3,075 to 3,939 µs, lint 21,949 to 21,773 µs. Non-ASCII paths also match correctly. | `ea9b0a8` |
| Use other modules' build jars on the classpath | A profile of new sessions had 25% of its samples listing directories | New-session wall p50 141 to 81 ms; 264 to 438 checks in 45 s; files with a lint median over 400 ms 7 to 0. Same outcomes and findings on 302 files. | `87ac578` |
| Start the heap at its limit, remove free-ratio flags | A shrinking heap stayed near the fixed marking threshold | One session 876 to 983 and 999 checks in 40 s, wall 40 to 28 ms, lint 39.1 to 27.5 ms; young collections 164 to 54, concurrent cycles 6 to 0. Ten-session work unchanged; resident 3.0 to 3.1 GB. | `b6a491d` |
| Stamp a fetched analyzer by its directory and read each file's attributes in one call | After a pause, planning made about 600 file-system calls for 200 analyzer jars | Planning after a 2 s pause 21 ms to 3 ms; back to back 0.3 ms to 0.15 ms. Read and before-an-edit hooks 23 and 25 ms to 6 ms | `e9d04fe` |
| Run the launchers on dash | macOS `/bin/sh` starts bash in POSIX mode in 16 to 18 ms; dash takes 11 ms | Launcher's hook path 44 ms to 28 ms back to back | `5ad5a17` |
| Build an update beside the running worker | Updates stopped hooks for the build's duration | Downtime 0.85 s in place of the build's minutes | `4b01538` |
| Repeat an analyzer's first run 150 times in the background | The worker exits after two idle hours, so most real checks ran before the JIT had compiled the analyzers: in a day's event log, detekt with type resolution took 176 ms and lint 186 ms at the median | Checks after a 2 s pause on a fresh worker, two runs each: detekt with type resolution 51.6 / 141.4 to 39.9 / 106.4 ms, lint 69.7 / 174.4 to 53.2 / 119.8 ms. First check of a file with an existing compiler session 266 to 235 ms and 380 to 328 ms. Spotless and detekt unchanged. One core is busy for about 22 s once per worker start. 400 repeats were no better than 150. | `7bde021` |
| Scan the checkout at turn end only when a tool call could have changed a file without notifying the worker | Every stop ran `git status`, which was 190 ms of the stop's 212 ms | A stop after a shell command, an edit or a read takes 6 ms, against 192 ms when the worker scans the checkout. It still scans after any other tool call and at every stop in Codex, which reports only shell commands and patches. In a day of the live worker's event log, 143 of 203 turn ends needed no scan. | `cf1bc7e`, `0dccf5b` |
| Find the launcher's home without `dirname` | Starting a system binary costs about 5 ms on this machine, and the launcher started `dirname` on every run | Launcher ping 25.1 to 20.1 ms, command hook 33.9 to 29.3 ms, and 52.4 to 45.7 ms through `/bin/sh -c`, as a harness runs it. An earlier trial that also dropped the here-document had measured no change. | `dde9d36` |
| Remove periodic garbage collection | After a collection cycle observes newly compiled code, the JVM discards compiled code unused for two collection cycles. With `-XX:G1PeriodicGCInterval=60000`, it ran a cycle about every three minutes while the worker was not analyzing. A session that ran shell commands for twelve minutes without an edit left the worker with 5 MB of its 129 MB of compiled code. The flag dated from when the heap could shrink, and has returned no memory since the initial heap size was set to its limit | First checks of 12 files after 20 such minutes: lint 278.5 / 756.2 to 115.4 / 182.4 ms, detekt with type resolution 215.7 / 710.2 to 60.5 / 136.1 ms, with 150 MB of compiled code retained instead of 5 MB. The JVM no longer runs garbage collection when the worker only answers hooks. See [After a stretch without edits](#after-a-stretch-without-edits). | `c40bf80` |

### Kept for the code with no change in speed

| Attempt | Why | Result | Commit |
|---|---|---|---|
| Run the build's own Spotless steps in place of the ktlint analyzer | Run Spotless directly instead of reproducing its ktlint integration | About the same speed: 15.1 ms after a 2 s pause in the current numbers, against 18 ms after 1 s idle for the ktlint analyzer in the earlier ones, though Spotless makes a ktlint engine for every call. | `2eec84b` |
| JDK loopback HTTP and Unix socket; harness JSON and a line protocol | Use harness-native hooks without starting a JVM for each event | Kept the JDK's transport classes. Other transports and wire formats were not measured. Stored results then used protokt. | `537990e` |
| Run and profile on JDK 27 | Match the repository's build toolchain | JDK 27 and 21 gave the same findings on 60 comparisons with the stock tools. No speed difference measured. | `537990e` |
| SQLite result store with protokt and expiry | Per-result JSON files reached 515 MB without expiry | Rows and retention were bounded, with writes batched off the request thread. No speed difference measured. | `e992b1d` |
| Register a retired event dispatch thread per tool class loader | Analysis API repeatedly entered shared AWT locks | Contended entries fell to one in ten seconds; throughput did not move because locks were too brief outside profiling. | `076cf7f` |
| `ThreadPoolExecutor` with lanes | Reuse Java concurrency instead of owning threads and wakeups | Lone p50 stayed 35 ms; ten-session throughput 195 to 182 checks/s in one run, which is within noise. | `1c3123f` |
| tomlj instead of regex catalog parsing | Regex skipped rich versions | Parsing went from 146 µs to 2.7 ms, once per catalog change. Kept because it reads rich versions correctly. | `85f9b77` |
| Hourly HdrHistogram metrics in SQLite | Real sessions may differ from benchmark traffic | Recording was a map lookup and a wait-free update. Its cost per check was not measured. | `9330e1a` |
| Kotlin collections and explicit locks | Prefer Kotlin idioms, lists and explicit concurrency | Same speed: ten sessions 181.9 to 188.9 checks/s, p50 39 to 38 ms. | `58be505` |
| Shared `Places` pool on `ConcurrentHashMap` | Replace locks guarding one map and duplicate eviction code | Same speed: 188.9 to 193.4 checks/s, p50 38 to 37 ms. Session acquisition and removal are atomic per key. | `e02949d` |
| Record compiler-session builds and edit-reply completeness | Synthetic traffic cannot establish how often agents wait for setup or late analyses | The metrics now record why a session was built and whether analysis finished within the reply after an edit. No effect on speed. | `f8b9e5f` |
| Discover source sets from lint models | Models specify covered source directories and test flags | Test fixtures: lint and detekt with type resolution 0 to 115 OK of 120; Android tests: lint 0 to 86 OK, detekt with type resolution 0 to 18 OK. No effect on speed. | `059adf4` |
| A virtual thread for every task, and locks in place of lanes | One model for the worker's concurrency: a job waiting for a busy compiler session occupies no thread, and no pool needs sizing | One run each, the pool with lanes against this: response after a pause 83.8 / 228.1 against 79.4 / 224.3 ms for detekt with type resolution and 109.8 / 283.1 against 103.5 / 268.1 ms for lint; four sessions back to back 104 against 118 checks/s and ten 182 against 174; eight files of one module at once 362 against 356 ms. Same speed. | `84a3e44` |
| No stock entry points | The seven fallbacks in 34 hours of real use were all on content that did not compile, where type-aware results are withheld anyway | detekt with type resolution reports the syntax error or the compiler errors and runs no rules: 5 to 12 ms for a file with a syntax error. Lint no longer covers Java files. | `84a3e44` |
| Results in memory only | In real use the SQLite store answered 302 of about 331,000 lookups, 301 of them in one hour of benchmarking | A restarted worker analyzes again. Not measured. | `57e34bf` |
| Stats in a JSON-lines log | Stats were the last use of SQLite, and a text file can be sent without conversion | Recording still only touches memory. The distribution went from 25 MB to 7.8 MB. | `63b7f9b` |

Alternating fresh workers on `911cd61` and `d5041d6` gave equal paced latency: 52/75/85 and 52/77/88 ms versus 54/76/84 and 50/76/84 ms. The apparent 36 to 53 ms regression came from the machine's state.

### Tried and dropped

| Attempt | Why | Result | Commit |
|---|---|---|---|
| GraalVM or native image | Asked whether it could make frequent checks faster | Discussed, not tried. The worker runs on HotSpot. | |
| Class data sharing | Reduce cold class loading | On JDK 21, cold start went from 795 to 355 ms. The launcher does not use an archive. | |
| Compile sooner with `-XX:CompileThresholdScaling` | Reach compiled code in fewer checks after a start | One session rotating through 12 files from a fresh worker, wall p50 for checks 1 to 12, 13 to 24, 25 to 48, 49 to 96, 97 to 192 and 193 to 384. Default: 469, 94, 73, 67, 42, 36 ms and 448, 94, 78, 68, 44, 39 ms. Scaling 0.5: 445, 90, 79, 52, 41, 31 ms. Scaling 0.2: 487, 95, 85, 74, 48, 34 ms. Scaling 0.1: 493, 119, 91, 57, 59, 35 ms. No setting was better across the windows, and the lower two made the first checks slower. | |
| Serial GC and early JVM flags | Avoid AppKit and numerous GC threads, bound memory | Serial GC was proposed early and never measured. Headless mode and the heap bounds stayed, on G1. | |
| Aggressive soft-reference expiry | Reduce retained compiler state and GC work | At 1 ms/MB ten sessions improved 100.2 to 112.3 checks/s in the early matrix, but the first check after idle rose from 340 to 731 ms. Kept the default. | |
| Soft-reference expiry at 50 ms/MB | Check an intermediate policy | Early ten-session throughput 92.9 checks/s, wall 97 / 161 / 301 ms, pauses 7.8%. Kept the default. | |
| Larger heap before request-cache release | Relieve old-generation pressure | Early 3 GB: 109.9 checks/s versus 100.2 at 2 GB; 4 GB with aggressive soft refs 119.1, resident 5178 MB. Later 3 GB gave no gain, so 2 GB stayed until a worker with dozens of sessions ran out of memory on it. The default is now 4 GB. | |
| Forced young generation and survivor sizing | Reduce collection overhead | Early ten-session 50 to 70% young: 92.4 checks/s; survivors one third: 85.6 and 16.2% pauses. Worse than default G1 sizing. Later young-generation floor also gave no gain. | |
| ZGC | Try concurrent collection | Early 3 GB ZGC: 33.3 checks/s, wall 219 / 560 / 1307 ms at ten sessions. Dropped. | |
| Parallel GC | Try a throughput collector | Early 2 GB: 59.3 checks/s, wall 99 / 364 / 830 ms, pauses 39.7%. Dropped. | |
| Too few analysis threads | Test whether a smaller pool reduced overhead | Early 8 threads: 66.5 checks/s at ten sessions; 16 threads 112.3. Later 12/24 comparison is above. | |
| User-interactive or time-constraint scheduling; helpers spinning during checks | Try to avoid idle ramp without constant work | No change after idle. | |
| Most-recently-idle thread wakeups in a handwritten pool | Reuse hot threads and wake only startable jobs | Handoff 4.0 versus Java executor's 5.4 µs; no whole-check difference. Thread ownership moved to Java concurrency. | `9f88e22`, replaced by `1c3123f` |
| Memory-mapped baselines | Avoid reading and copying baseline data | First 25 MB slice 33,278 versus 21,773 µs; new slice 109 versus 154 µs with all baselines mapped. Dropped. | |
| Duty-cycled busy thread | Keep cores fast with less CPU | Only a thread that is busy all the time keeps cores fast. See [After idle](#after-idle). | |
| Defer compiler diagnostics until findings need them | Diagnostics were 51.4% of detekt with type resolution | Still 20 ms/check. Cost moved to rules: `UnreachableCode` 6.9% to 20.2%, `NoNameShadowing` 0.8% to 12.4%. Ten sessions 183.3 versus 171.0 checks/s was noise. | `43275aa`, reverted by `0e5ca29` |
| Look for rebuilt modules on every check | A rebuilt jar must use a new cached session | About 900 file timestamps per classpath at 7 to 10 µs each after a pause: 6 to 9 ms on a paced check. The worker checks for rebuilt modules after responding instead. | |
| Full-time busy thread | Keep cores fast between events | Two paced sessions 53 to 28 ms, but 41 against 40 ms back to back and no gain at ten sessions. It cost one core while agents worked, so it was removed. | `e3db719`, removed by `68ac4cd` |
| Young generation floor of 40%; heap 35 to 50% free | Reduce collection overhead without fixing initial heap | 867 checks, 41 ms, 162 young collections and 14 cycles; 860 checks, 40 ms, 150 young collections and 12 cycles. Neither adopted. | `b6a491d` |
| Pretouch | Fault in the heap at start | 997 checks in 40 s, 28 ms, 54 young collections, no cycles; ten sessions 3,286 in 30 s. The worker was ready in 0.65 s against 0.47 s, with no gain. Not adopted. | `b6a491d` |
| ZGC at 2 GB on the heap-experiment build | Compare concurrent collection with G1 | 716 checks in 40 s, 50 ms, lint 49.3 ms, 3.1 GB resident; ten sessions 1,362 checks in 30 s. Cycles ran without pause; 3 GB not measured on this build. | `b6a491d` |
| Thread quality-of-service classes (user-interactive) for analysis threads | Try to shorten checks after idle | No change to a check after idle | |
| Helper threads starting work at the same moment as a check | Try to shorten checks after idle | No change to a check after idle | |
| Work running for 5, 10 or 20 ms before a check | Measure how quickly a core speeds up | Fixed 7.5 ms of work took 15.3, 13.7 and 11.8 ms, against 16.4 ms from idle | |
| Shorter launcher without `dirname` or a here-document | Reduce launcher work | No change | |
| Stream an event to the socket without retaining it | Reduce launcher work | 32 ms on sh, 17 ms on dash; dropped because events are lost while the worker is down | |
| One socket per harness, making a command hook one `nc` | Reduce process starts | About 26 ms warm; not adopted because it adds sockets and changes hooks that Codex users must trust again | |

Earlier paced workload: 0.5 to 1.5 s between checks (`bench load --think-ms 1000`), with and without the removed `ENTANGLER_KEEP_WARM_SECONDS=30` setting:

| Sessions | Wall p50 / p90 / p99 ms | With one thread kept busy | CPU cores, default and kept busy |
|---|---|---|---|
| 2 | 35 / 56 / 62 | 26 / 42 / 62 | 0.2, 1.2 |
| 6 | 40 / 80 / 97 | 31 / 75 / 96 | 0.6, 1.5 |
| 10 | 49 / 81 / 95 | 45 / 85 / 101 | 1.0, 2.0 |

On a quieter machine, two paced sessions measured 53 / 73 / 85 ms, 28 / 44 / 47 with the busy-thread setting, and 28 / 45 / 57 with an unrelated busy process.

## What is left

| Where | Size | Status |
|---|---|---|
| Sibling sources that are not compiled | In the [coverage sample](#coverage-by-source-set), 68 of 120 Android tests and 20 of 120 unit tests lost their type-aware findings | The worker supplies up to 96 of the module's Kotlin files as source to lint and type-resolution detekt; see [what one costs](#sources-read-beside-a-file) |
| Process starts in command hooks | 70 to 156 ms for Claude Code's session start and prompt and Codex's session start. About 30 ms of that is the shell the harness starts before the launcher runs | HTTP and MCP hooks start no process, but they cannot start a worker that is not running |
| Planning after a pause | 3 ms | About 80 file timestamps: the Gradle-cache jars referenced by Spotless's steps, the tool-half jars and the settings files |
| A core's first milliseconds after idle | Fixed work takes about twice as long for its first 15 to 30 ms after at least 0.2 s idle | None of the experiments changed it |
| A stop that scans the checkout | 195 ms, nearly all of it `git status`, which takes 199 ms run alone: about 20 ms starting git and reading the index, 90 ms scanning tracked files, 80 ms untracked directories | Every stop in Codex, and in Claude Code a stop after a tool call other than a shell command, an edit or a read. The tree has about 60,000 files. `core.fsmonitor` would reduce scan time; the repository owner decides whether to enable it |
| A file's first checks | Lint takes 66 ms on a file's fourth to ninth checks and 57 ms after 30 more; detekt with type resolution 51 and 44 ms | The JIT compiles code as analysis executes it. The worker repeats each analyzer's first run in the background to compile the code used for that file. [Compiling sooner](#tried-and-dropped) did not help |
| A worker's first checks | 556 ms for lint and 384 ms for detekt with type resolution: the median first check of 12 files right after a start | The worker loads classes and builds each module's compiler sessions before the JIT has compiled any code. In Claude Code, the read hook starts a file's first check before the edit |
| Lint resolution and setup | Earlier profile: first resolution 27%, setup about 6% of lint | Nothing more is reused |
| The large project's `lint.xml` pattern | Earlier profile: up to 9.6% of lint on a file with many baselined incidents | A change to that project |
| New sessions reopening jars | Earlier profile: about 13% of a new session | IntelliJ's zip handler keeps only 20 jars open. Not addressed |

The large project's `lint.xml` uses an ignore pattern under `all` that begins and ends with `.*`. Lint applies the pattern with `find()` to every incident's message and path before filtering incidents against the baseline. Matching cost 121.8 µs on a 376-character message and 11.35 µs on a 115-character path. Without the leading and trailing `.*`, the pattern matches the same strings in 0.27 and 0.06 µs. That project's config was not changed.

## Tools

The `bench` module provides the benchmark commands. Run one with `./gradlew -q :bench:run --args="git <worktree>"`, or after `./gradlew :bench:installDist` as `bench/build/install/bench/bin/bench git <worktree>`.

This document uses `bench` for the installed program. Use `--help` on a command for its description. `profile.sh` and `jvm.sh` run the installed program.

Most commands send content over the worker's socket without editing files. For `bench hooks`, use a clean worktree and mode `on`: this command edits and restores files. `jvm.sh` restarts the worker with each setting. JFR recordings go under `tmp/` in the worker's [cache directory](../bin/README.md#state-on-disk) and are deleted when they are a day old.

| Command | Answers |
|---|---|
| `bench cycle <worktree>` | Steady analysis and per-analyzer timing; rotating through the module list builds new compiler sessions |
| `bench hooks <worktree> [--harness claude\|codex] [--skip N]` | Hook wall time and time inside the worker; [procedure](#hooks-as-claude-code-sends-them) |
| `bench analyzers <file>... [--label NAME] [--warm-up N]` | First-check and paused analyzer times; [procedure](#analyzers-by-kind-of-file) |
| `bench load <worktree>` | Throughput, latency, slowdown against alone, CPU and memory for 1 to 10 sessions, back to back or with `--think-ms` |
| `bench burst <worktree> <probe file> <module file>...` | Simultaneous checks, with file paths relative to the worktree: module completion, analyzer times, a probe elsewhere and agreement with checks alone |
| `bench idle <file>... [--hooks S]` | Check times after idle periods or shell-command events every S seconds, and the amount of compiled code the JVM retains |
| `bench consistency <worktree>` | Whether concurrent analyses produce the same findings as isolated analyses |
| `jvm.sh <worktree> <sessions> <seconds> <think ms> "<label>;<JVM options>"...` | `bench load` under different JVM settings |
| `bench threads` | Cores in use per kind of thread, from a native sample |
| `bench rules <worktree>` | Estimated cost of lint detectors, detekt rules and Spotless's ktlint rules from sampled stacks while sessions check files |
| `bench coverage <worktree>` | Analyzer results for a sample of files from every source set: OK, DEGRADED, SKIPPED or FAILED, with reasons |
| `bench git <worktree>` | What the git commands behind a hook cost in a worktree |
| `profile.sh`, `bench jfr-tree`, `bench jfr-owners` | JFR call trees per analyzer, and time attributed to each code owner |
| `profile.sh lock-start`, `bench locks` | Blocked thread time, attributed to the waiting code |
| `./gradlew :worker:benchmark` | JMH: baseline slices, file facts, class directory listings, short-lived caches, version catalogs and hook parsing |

## Environment

Experiments on the repository and the machine from earlier in the work. Their timings are not current.

### Repository state

The large project's repository had several thousand packs and a quarter of a million loose objects; opening an object cost 0.26 s. `git repack -d -l --geometric=2 --write-midx` left 6 packs and no loose objects:

| Command | Before | After |
|---|---|---|
| `status` | 424 ms | 162 ms |
| `diff-index --cached HEAD` | 270 ms | 15 ms |
| `show HEAD:<file>` | 266 ms | 12 ms |
| `cat-file --batch`, 20 files | 274 ms | 13 ms |

`maintenance.auto` is on and git was upgraded to 2.98.0. For this partial clone, `git maintenance run --task=incremental-repack` rewrites promisor packs without their promisor mark; geometric repack preserves it.

### File watcher

| Status workload, about 60,000 tracked files | Median |
|---|---|
| Full-size scratch checkout without watcher | 141 ms |
| Worktree with build outputs | 162 ms |
| Scratch checkout with `core.fsmonitor true` | 53 ms |
| Watcher with one modified tracked file and one new untracked file | 57 ms, both reported |

The watcher used 6 MB resident per worktree. Its 53 ms status included 11.4 ms asking the daemon and 20 ms walking cached directories, with no `lstat` calls. Entangler does not enable it.
