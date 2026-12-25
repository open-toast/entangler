# Performance record

A check sends one file through all four file analyzers. On the final build its wall p50 is 50 ms after a two second pause and 29 ms back to back. New compiler sessions, worker warm-up and stops are separate workloads below.

We profile first, benchmark the proposed change to confirm its effect, and keep what pays. Experiments can be committed and reverted so the record includes what failed. The tables distinguish improvements from changes kept for the code and experiments we dropped.

## Current numbers

Measured 2026-12-24 on an Apple M5 Max, 18 cores, 128 GB, wall power, Amazon Corretto 27.0.1.1, in largeapp worktrees. Synthetic requests carry unseen content to avoid cached answers.

### Hook steps and file checks

Final build, HTTP endpoint, two second pause before each event, 12 sessions with one file each (`hooks.py`):

| Step | Wall p50 | p90 |
|---|---|---|
| Session start | 82 ms | 90 ms |
| Prompt | 78 ms | 84 ms |
| Read | 5 ms | 10 ms |
| Before an edit | 5 ms | 8 ms |
| After an edit | 50 ms | 89 ms |
| Stop | 197 ms | 300 ms |

Session start and prompt are installed as command hooks that run the launcher, so they pay for process starts: 82 and 78 ms at p50, measured over 12 sessions with a 1.5 s pause. Sent straight to the HTTP endpoint the same two events took 7 and 1 ms. The hooks before and after a shell command are not measured.

The script never writes to the worktree, so it measures the two parts of a reply after an edit separately: the HTTP reply with nothing new to wait for (2 ms, p90 4 ms) and a check of unseen content over the socket (50 ms, p90 89 ms). The After an edit row is the check. It is the most a reply waits, because the check starts before the edit is written. The first round is excluded. Stop is almost all `git status`.

| Analyzer | After a 2 s pause, p50 | Sent back to back, p50 |
|---|---|---|
| ktlint | 16 ms | 6 ms |
| detekt | 14 ms | 6 ms |
| detekt with type resolution | 41 ms | 17 ms |
| Android lint | 47 ms | 29 ms |
| The check | 50 ms | 29 ms |

They run side by side. A check without a kept compiler session is 85 ms (lint 84 ms, typed detekt 64 ms). Repo checks run in about 0.6 s and reuse in about 1 ms while git reports the worktree unchanged. Final concurrent consistency: 1,273 checks, 5,092 analyses, 0 differences.

### Earlier load measurements

These tables predate the heap-at-limit default. They remain measurements of those builds, not final-build throughput. Session *i* checks file *i* of [files.txt](files.txt), 81 to 596 lines. Alone, the ten files took 36, 17, 44, 22, 65, 9, 43, 13, 56 and 21 ms.

Sessions sending their next check as soon as the last one returns (`bench/load.py`):

| Sessions | Checks/s | Wall p50 / p90 / p99 ms | Slowdown against alone, median / worst session | CPU cores | Resident MB |
|---|---|---|---|---|---|
| 1 | 28.5 | 35 / 37 / 42 | 0.97 / 0.97 | 2.6 | 2696 |
| 2 | 83.1 | 18 / 36 / 42 | 1.02 / 1.06 | 4.7 | 2549 |
| 4 | 112.2 | 30 / 57 / 85 | 1.35 / 1.47 | 8.8 | 2437 |
| 6 | 162.8 | 30 / 74 / 128 | 1.56 / 1.98 | 12.2 | 2615 |
| 8 | 204.5 | 29 / 91 / 133 | 1.68 / 2.14 | 15.5 | 2615 |
| 10 | 195.0 | 36 / 120 / 177 | 2.21 / 2.70 | 16.6 | 2804 |

The `Places` build (`e02949d`) measured the same as this table within run-to-run noise: 28.1, 81.4, 114.0, 156.9, 192.8 and 193.4 checks/s for the same session counts, with wall p50 / p90 / p99 of 35/37/42, 19/37/42, 28/56/85, 31/83/126, 30/96/139 and 37/119/174 ms.

One file, by analyzer, back to back and after the worker has been idle (`bench/idle.py`):

| Idle before the check | Wall ms | ktlint | detekt | detekt with type resolution | lint |
|---|---|---|---|---|---|
| None | 32 | 9 | 7 | 30 | 32 |
| 1 s | 55 | 18 | 17 | 48 | 52 |
| 60 s | 59 | 18 | 17 | 48 | 54 |

Outside the analyzers a check costs about 30 µs: 7 µs to hand its four jobs to the pool, 4 µs to parse the hook event, 6 µs to hash the content, 10 µs to stamp a classpath and 1.4 µs for a result-store miss (`./gradlew :worker:benchmark`).

### End of a turn

The final hook measurement above supersedes the reused-stop row below. These are earlier stop measurements; the other rows predate the git repack and upgrade. A later single stop running repo checks measured 598 ms at p50.

| Stop | Wall p50 / p90 ms |
|---|---|
| The stop hook, worktree as the last repo-check run found it (earlier worker metrics) | 199.7 / 202.8 |
| The stop hook, repo checks run | 1127 (one run) |
| Repo checks alone, 1 worktree (`bench/stops.py`) | 684 / 962 |
| Repo checks alone, 4 worktrees at once | 1959 / 2831 |
| Repo checks alone, 10 worktrees at once | 4399 / 7572 |

One stop's repo checks slow file checks in four other sessions from 27 / 53 ms to 40 / 85 ms (p50 / p90) while they run.

### Memory and collection

Final resident memory under load is 3.0 to 3.2 GB with a 2 GB heap and 240 to 280 MB metaspace. The following table predates the heap-at-limit default; its collection counts are historical.

| Measure | Value |
|---|---|
| Heap limit | 2 GB |
| Heap used with 10 kept sessions per type-aware analyzer | 1.3 GB |
| Metaspace | 271 MB |
| Resident memory | 2.4 to 2.8 GB |
| G1 region size; old; humongous | 1 MB; 792 MB; 41 MB |
| Code cache | 120 MB of 245 MB, never full |
| One session, 40 s | 136 young collections, 276 ms total pause, longest 2.8 ms |
| Ten sessions | 356 young collections, 1,492 ms total pause, longest 5.8 ms |

G1 starts marking at a fixed 70% occupancy. Kept sessions hold the heap near its adaptive threshold, which otherwise causes back-to-back marking. The common fork-join pool is capped at 2 threads so the analyzers' cache upkeep does not wake a thread per core. JDK 27 enables compact object headers by default; no flag is set for them.

### What limits a check

| Workload | Limit |
|---|---|
| One session with kept sessions | Analyzer work, chiefly lint |
| Many sessions back to back | Allocation: at 6 sessions a check used 1.4 times its processor time alone; allocating threads retained 0.88 of their speed at 6 threads and 0.71 at 18 in `Cores.java`. |
| Paced sessions | Cores slowing during idle gaps |
| New compiler sessions | Classpath setup and first resolution |
| Stop with reusable repo checks | `git status` |

## Where the time goes

Six hours of worker metrics, 220,000 checks and up to ten concurrent sessions, before the dependency-jar change:

| Series | p50 ms | p90 ms | p99 ms |
|---|---|---|---|
| lint, kept session | 34.6 | 100.9 | 207.9 |
| detekt with type resolution, kept session | 18.4 | 71.7 | 148.5 |
| detekt | 5.7 | 18.0 | 39.9 |
| ktlint | 6.0 | 19.1 | 41.5 |
| lint, new session | 278.5 | 1,024 | 1,441.8 |
| detekt with type resolution, new session | 235.5 | 864.3 | 1,294.3 |
| Stop hook | 199.7 | 202.8 | |
| `git status` inside stop | 196.6 | 201.7 | |

An earlier one-session profile rotating through files puts 99.2% of analysis-thread samples inside bridges: lint 46.2%, both detekt modes 42.2%, ktlint 10.8%. Adapters outside bridges are 0.63%, including lint report parsing 0.24%, the one-file shadow project 0.12% and the project descriptor 0.07%. The pool is 0.13%.

Outside analyzers, a check costs about 30 µs: pool handoff for four jobs 7 µs, hook parsing 4 µs, content hashing 6 µs, classpath stamping 10 µs and a result-store miss 1.4 µs. Remaining worker locks together cost about 8 µs of waiting per check at ten sessions: `Pool.lock`, `Session.turn`, detekt `Slot.changing`, lint `Seat.turn`, `Metrics.flushing` and `EventLog.appending`.

The profiles name compiler representations: PSI is the parsed source tree, UAST is lint's language-independent syntax tree, FIR is Kotlin's front-end intermediate representation, and K2 is the Kotlin compiler front end performing resolution.

### Final profile

One session rotating through 12 files, share of analysis-thread samples: lint 41.0%, typed detekt 34.5%, ktlint 12.0%, detekt 11.9%, outside the bridges 0.7%.

### Lint

| Own share | Work on the final build |
|---|---|
| 45% | First `resolveToCall` K2 resolution is 27% of lint, plus UAST traversals and about 6% setup per run: project descriptor, 600 file stats, `lint.xml`, detectors and report. |

### Detekt

| Mode | Own share | Work on the final build |
|---|---|---|
| Syntax | 60% | About 100 rules each walk the PSI tree: `treeElementToPsi` 15%, `KtTreeVisitorVoid.visitElement` 12%, `acceptChildren` 9%, `getFirstChild` 8%, `KtElementImplStub.accept` 6%, `getNextSibling` 4%. |
| Typed | 10.5%, compiler diagnostics 51% | K2 body resolution 35% of typed detekt, compiler checkers 20%, rules 44% (`NestedScopeFunctions` about 10%). |

Compiler diagnostics are collected on every typed run. Detekt rules read them, and the worker uses the verdict to withhold lint findings for invalid content. Deferring the worker's request moved its cost to the rules, without saving time.

### Ktlint

This profiles the ktlint bridge, which the build's own Spotless steps have since replaced. ktlint is still what runs, so the share by rule holds.

| Own share | Work on the final build |
|---|---|
| 77% | Each rule walks every node. Walking is 58% of ktlint: recursion 27%, `TreeElement.getStartOffset` 14%, suppression 6.5%, child arrays (`getChildren`, `countChildren`) 11%. |

### New compiler sessions

Before dependency jars, a one-thread profile with every check in a module without a kept session, measured medians of 130.8 ms for detekt with type resolution and 153.4 ms for lint, against 18 and 35 ms with kept sessions. Lint's run accounted for 41.9% of analysis time, detekt's run 35.2%, building detekt's session 10.3%, and building lint's environment 6.5%.

| Phase | Work within that phase |
|---|---|
| Build detekt session | Add classpath roots 53.7%: read `.kotlin_module` 21.2%, list directories 32%; standalone stub index 11.2%, config validation 5.5%, default YAML 5.2% |
| Build lint environment | Add roots 75.7%, with 47.7% listing directories |
| First typed detekt run | Directory listing 24.6%, FIR resolution 24.5%, class files to Java classes 15.9%, files and jars 15.8%, Kotlin metadata 12.7% |
| First lint run | Directory listing 23.0%, files and jars 19.7%, binary Java 15.2%, FIR 13.5%, deserialization 10.4% |

The classpath caused repeated directory listings: across 60 sample modules the median had about 280 jar roots and 300 dependency class directories, and the largest had about 1,500 directories. AGP's lint model names project dependencies without jars; the worker resolved them to class directories, which Kotlin's standalone file system lists on each lookup. Existing build jars were current for nearly all Android jars and all JVM jars.

Those jars now go on the classpath (`87ac578`). A module that has compiled since its jar was made, which its newer `META-INF/*.kotlin_module` shows, stays its class directories, and so do a module's own classes. The jar locations come from the sync, as what each project's `apiElements` configurations publish.

One thread, 60 files from 60 modules, 12 kept sessions, 45 s after a 75 s warm-up, fresh worker per row (`cycle.py`):

| Dependency roots | Checks in 45 s | Wall p50 | Typed detekt median | Lint median | Files whose median exceeded 400 ms |
|---|---|---|---|---|---|
| Class directories | 264 | 141 ms | 119.8 ms | 140.0 ms | Lint 7, typed detekt 1 |
| Existing build jars | 438 | 81 ms | 63.2 ms | 80.5 ms | 0 |

The committed build measured 464 checks, 79 ms, 59.8 ms and 78.7 ms on the same workload.

Jars speed up checks that build compiler sessions, not kept sessions. One session rotating through 12 files measured 845 and 861 checks in 40 s with jars (41 and 42 ms), against 821 with directories (42 ms), with a fresh worker each time. A reading of 1,020 checks and 29 ms immediately after ten sessions was the heap effect below, not a jar improvement. The final new-session check is 85 ms.

Directory listings fell from 25.0% to 3.6% of analysis-thread samples; `JvmPackagePartProvider.addRoots` went from 23.5% to 20.0%, and jar opening and reading from 7.9% to 19.9%. `ZipFile.<init>` remains in about 13% of samples: IntelliJ's `ZipHandler` keeps at most 20 jars open while a classpath has about 580. Reopening jars is not addressed.

On 302 files, every analyzer's outcome and findings were the same with jars as with class directories. 400 ms is how long a reply after an edit waits, so a new session no longer misses it on any of the 60 files.

A jar can be rebuilt while the worker runs, which a class directory hid:

- A classpath's stamp includes when each module on it, and the module itself, was last built, so a rebuild names a new kept session and new results. Before, a kept session never noticed rebuilt classes.
- Reading those times costs 1.2 µs per file on a busy machine and 7 to 10 µs after a 1.2 s pause. A typical classpath has about 900 such files, so a check answers from what the worker last saw and the worker looks again afterwards, at most once a second. The first check after a build may use the session from before it.
- The jar file system gives every compiler environment in a class loader the entry list it read first. A session built after a rebuild resolved changed classes and missed added ones. The bridges drop that list when a classpath jar's modification time has changed (`RebuiltJarTest`).

### After idle

Cores slow down when idle. After 1.2 s of idleness, arithmetic took 557 µs per chunk with one thread busy continuously, 1,016 to 1,295 µs with duty cycles from 50% down to 1%, and 1,008 to 1,337 µs without one. Partial busy work does not retain the fast state.

Every analyzer is two to three times slower after a pause than back to back because cores slow down. The busy thread that hid this was removed; its measurements are in “Tried and dropped.”

### Worker warm-up

One session rotating through 12 files, before the heap change:

| Checks since worker start | Wall p50 | Lint | Typed detekt |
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

With the heap at its limit, the same windows through check 768 are 468, 97, 79, 61, 48, 38 and 33 ms. Real sessions encounter the early windows after each worker start. Startup analysis to hide this JIT warm-up is not implemented.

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
| `-Xms2g`, now default, no free-ratio flags | 983 and 999 | 28 ms | 27.5 | 54, 0 | 3.0 to 3.1 GB |
| Default plus `-XX:+AlwaysPreTouch` | 997 | 28 ms | 27.2 | 54, 0 | 2.2 GB at start, 3.0 GB |
| ZGC, 2 GB | 716 | 50 ms | 49.3 | Cycles ran without pause | 3.1 GB |

A heap allowed to shrink to fit stayed about 70% full, where the launcher starts G1 marking, so marking ran almost continuously. A burst expanded it to its limit, stopping marking until it shrank again. Starting at the limit removes that cycle. Lint is chiefly affected; typed detekt went from 16.9 to 15.6 ms, ktlint and detekt were unchanged.

Ten sessions for 30 s: 3,272 and 2,809 checks with the default, 3,286 with pretouch, 1,362 with ZGC at 2 GB. ZGC at 3 GB was not measured on this build. Worker start to ready is 0.47 s, or 0.65 s with pretouch. G1 stays, the heap stays 2 GB and starts there; pretouch is not adopted.

### Stop hook

An unchanged stop now costs about 200 ms, almost all `git status`. A worktree with build outputs took 162 ms for status: 66.8 ms of `lstat` and 74.2 ms walking thousands of untracked directories. Repo-check reuse avoids running the checks again; shell changes are read from the commit in one `cat-file --batch` process. See the environment section for the object store and file watcher measurements.

## Rule costs

Final build, ten sessions:

| Analyzer | Median | Leading owners |
|---|---|---|
| Lint | 42 ms | Itself 44.6%, annotation checks 11.7%, `ApiDetector` 8.1%, `ExperimentalDetector` 6.6%, project checks 2.7% and 2.3% |
| Typed detekt | 22 ms | Diagnostics 50.8%, itself 10.5%, `NestedScopeFunctions` 9.7%, `UnreachableCode` 6.8%, `UnusedImport` 4.9%, `UnusedPrivateProperty` 3.7% |
| Detekt | 6 ms | Itself 60.2%, `DeprecatedBlockTag` 5.0%, `LargeClass` 3.3% |

The full tables below are from the preceding build and remain valid for that workload.

```sh
bench/rules.py <worktree> [--sessions 10] [--seconds 30] [--rows 20]
```

`rules.py` records a JFR stack sample every millisecond while sessions check files. Each sample belongs to the first rule frame below the analyzer's entry point, including everything that rule calls and type resolution it is first to request. Sample shares describe the checked files; milliseconds per check multiply that share by the analyzer's median time and are estimates.

`jfr_owners.py` performs attribution alone for a chosen root frame and owner pattern. This keeps rule attribution repeatable when compiler work moves between the bridge and a rule.

10 sessions, 30 s, 171.0 checks/s, wall p50 / p90 / p99 41 / 135 / 203 ms, 62402 samples on analysis threads

### lint: 40 ms per check, 30709 samples

| Rule | Share | ms per check |
|---|---|---|
| (the analyzer itself) | 51.7% | 20.67 |
| (annotation checks) | 11.5% | 4.61 |
| ApiDetector | 8.7% | 3.49 |
| (project check) | 3.6% | 1.42 |
| (project check) | 2.4% | 0.97 |
| (project check) | 2.0% | 0.81 |
| (project check) | 1.6% | 0.65 |
| ExifInterfaceDetector | 1.4% | 0.54 |
| (project check) | 1.3% | 0.51 |
| (project check) | 1.2% | 0.49 |
| WrongImportDetector | 1.2% | 0.48 |
| (project check) | 1.1% | 0.44 |
| (project check) | 1.0% | 0.41 |
| (project check) | 1.0% | 0.39 |
| RecyclerViewDetector | 0.9% | 0.35 |
| (project check) | 0.8% | 0.32 |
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

Rows are oldest first within each group. Numbers describe the named experiment's build, not a common baseline. A blank commit means the discussion records the work without a separate commit.

### Made a check faster

| Attempt | Why | Result | Commit |
|---|---|---|---|
| Keep detekt compiler sessions and analyze in-memory files | Real classpath setup cost 236 ms warm with 196 jars, 422 ms with 779 | The later JDK 27 profile measured typed detekt at 32 ms. Stock comparisons checked findings with and without baselines. | `537990e` |
| Keep lint's compiler environment | Re-resolving libraries took about 70 to 80% of warm lint time | Replaced the stock per-run environment with a kept environment; the pre-bridge JDK 27 profile was 188 ms p50. No isolated post-change number is recorded. | `537990e` |
| Slice repository baselines per file | Both tools require a baseline path; repository baselines are large | Kept per-file slices rather than passing the full baseline. No isolated initial timing. | `537990e` |
| Shared analysis pool with lanes | One thread per analyzer serialized unrelated sessions | Ten back-to-back sessions went from 3.7 to about 100 checks/s. | `e992b1d` |
| Share kept sessions across worktrees by rules, configuration and classpath | Equivalent worktrees can reuse compiler state | Kept as part of the shared-pool rewrite; no isolated timing. | `e992b1d` |
| Share detekt loaders and memoize file facts | Repeated planning and loaders added work and metaspace | Combined rewrite: planning 2.36 to 0.26 ms, metaspace 273 to 211 MB, wall p50 70 to 62 ms. | `e992b1d` |
| Ktlint format once, lint positions only if content changes | Avoid repeating work on clean files | Ktlint 18.5 to 9.8 ms in the combined rewrite. | `e992b1d` |
| Run the build's own Spotless steps in place of the ktlint bridge | Match what Spotless does by running it, instead of porting how it calls ktlint | Not benchmarked. `bin/entangle check` printed a median of 2.7 ms a file over largeapp files sent back to back, against 6 ms for the bridge, though Spotless makes a ktlint engine for every call. | |
| One job per repo check on a separate pool | Run repository checks concurrently | Kept; no isolated initial speed measurement. | `e992b1d` |
| Clear each request's compiler caches | Soft references retained every request file and syntax tree | Reachable request files 2,108 to none; live heap about 1.35 GB to 783 MB. Ten sessions 106 to 116 checks/s, pauses 8.6% to 3.3%, p99 247 to 182 ms; one-session p50 38 to 34 ms. Lint also loads the file once per run. | `ac7be2d` |
| Size analysis pool above core count | Twelve threads queued short work behind long jobs | 12 to 24 threads: ten-session throughput 116 to 170 checks/s; worst slowdown 5.8 to 2.9 times alone. Default is four thirds of cores, capped at 32. | `9f88e22` |
| Queue repo checks slowest first | Completion waits on the slowest check | Kept; no isolated timing. | `9f88e22` |
| Fixed G1 marking threshold and common pool of 2 | Concurrent marking used 1.67 cores and cache upkeep 0.95 at six sessions | Six-session throughput 158 to 181 checks/s, ten 167 to 200; lone p50 / p90 / p99 34 / 41 / 56 to 32 / 35 / 41 ms; ten-session resident 3.0 to 2.7 GB. | `0647b85` |
| Cheaper git tree state and repo-check reuse | Full untracked scan cost 2.1 s; unchanged stops reran checks | Status fell to 0.42 s using cached untracked directories and targeted listing. Unchanged stop about 2.8 s to 471 ms, before later git work. Reuse also includes check jars. | `0660b62`, `8d11e47` |
| Batch committed content reads | One `git show` per shell-changed file paid object lookup each time | Forty files had cost 12 s of the stop's 20 s budget; one `cat-file --batch` replaces those processes. | `c26d118` |
| Geometric git repack and git upgrade | Thousands of packs made every object-opening command slow | Status 424 to 162 ms; unchanged stop 449 / 468 to 200 / 203 ms, first-event edit 330 / 350 to 17 / 45 ms. Git upgraded to 2.98.0. | |
| Caffeine result cache, memo, sessions and repo-check runs | Replace handwritten caches and coalesce in-flight work | In-memory lookup at ten threads 0.623 to 0.026 µs; one thread 0.008 to 0.037 µs. Expired memo entries now leave without another read. No whole-check gain established. | `d98edfc` |
| Concurrent loader cache and borrowed SQLite read connections | Lock profile found jar stamping under a shared lock and one queued JDBC reader | Across 7,165 checks, loader waits were 436 ms, worst 10.9 ms; SQLite 140 ms, worst 13.2 ms. Both disappeared; all monitor waits 1,308 to 568 ms, worst 19.3 to 8.4 ms. | `09b4190` |
| Stream baseline slices and search bytes | Avoid ISO-8859-1 string round trips and per-entry copies | New slice 444 to 154 µs; no-entry slice 444 to 0.043 µs. First detekt slice 3,075 to 3,939 µs, lint 21,949 to 21,773 µs. Non-ASCII paths also match correctly. | `ea9b0a8` |
| Put other modules on the classpath as the jars their builds made | A profile of new sessions had 25% of its samples listing directories | New-session wall p50 141 to 81 ms; 264 to 438 checks in 45 s; files with a lint median over 400 ms 7 to 0. Same outcomes and findings on 302 files. | `87ac578` |
| Start the heap at its limit, remove free-ratio flags | A shrinking heap stayed near the fixed marking threshold | One session 876 to 983 and 999 checks in 40 s, wall 40 to 28 ms, lint 39.1 to 27.5 ms; young collections 164 to 54, concurrent cycles 6 to 0. Ten-session work unchanged; resident 3.0 to 3.1 GB. | `b6a491d` |

### Kept for the code with no change in speed

| Attempt | Why | Result | Commit |
|---|---|---|---|
| JDK loopback HTTP and Unix socket; harness JSON and a line protocol | Use harness-native hooks without starting a JVM for each event | Kept JDK transport classes; no comparative transport or wire-format measurement is recorded. Protokt is used for stored results. | `537990e` |
| Run and profile on JDK 27 | Match the repository's build toolchain | JDK 27 and 21 matched on 60 stock-tool comparisons; no isolated runtime speed gain established. | `537990e` |
| SQLite result store with protokt and expiry | Per-result JSON files reached 515 MB without expiry | Bounded rows and retention, batched off-thread writes; no isolated speed gain established. | `e992b1d` |
| Register a retired event dispatch thread per bridge | Analysis API repeatedly entered shared AWT locks | Contended entries fell to one in ten seconds; throughput did not move because locks were too brief outside profiling. | `076cf7f` |
| `ThreadPoolExecutor` with priority queue and lanes | Reuse Java concurrency instead of owning threads and wakeups | Lone p50 stayed 35 ms; ten-session throughput 195 to 182 checks/s in one run, treated as the same medians. Replaced by the next row. | `1c3123f` |
| Pool with lanes over a fixed thread pool | Avoid removing queued lane work to let urgent jobs overtake it | Handoff 5.4 versus 5.2 to 5.5 µs; ten-session throughput 185 versus 182 checks/s. Same speed with simpler lane scheduling. | `911cd61` |
| tomlj instead of regex catalog parsing | Regex skipped rich versions | Parse 146 µs to 2.7 ms, once per catalog change; correctness and reuse win over a handwritten parser. | `85f9b77` |
| Hourly HdrHistogram metrics in SQLite | Real sessions may differ from benchmark traffic | Map lookup and wait-free recording; no isolated whole-check cost established. | `9330e1a` |
| Kotlin collections and explicit locks | Prefer Kotlin idioms, lists and explicit concurrency | Same speed: ten sessions 181.9 to 188.9 checks/s, p50 39 to 38 ms; no causal gain claimed. | `58be505` |
| Shared `Places` pool on `ConcurrentHashMap` | Replace locks guarding one map and duplicate eviction code | Same speed: 188.9 to 193.4 checks/s, p50 38 to 37 ms. Session acquisition and removal are atomic per key. | `e02949d` |
| Record compiler-session builds and edit-reply completeness | Synthetic traffic cannot establish how often agents wait for setup or late analyses | Metrics distinguish build reasons and demand; no speed claim. | `f8b9e5f` |
| Discover source sets from lint models | Models name covered source directories and test flags | Test fixtures: lint and typed detekt 0 to 115 OK of 120; Android tests: lint 0 to 86 OK, typed detekt 0 to 18 OK. No speed claim. | `059adf4` |

The paced A/B of `911cd61` against `d5041d6`, alternating fresh workers, found equal latency: 52/75/85 and 52/77/88 ms versus 54/76/84 and 50/76/84 ms. The apparent 36 to 53 ms regression was machine state.

### Tried and dropped

| Attempt | Why | Result | Commit |
|---|---|---|---|
| GraalVM or native image | Asked whether it could make frequent checks faster | Discussed; no implementation or measurement recorded. The worker remains on HotSpot. | |
| Class data sharing | Reduce cold class loading | On JDK 21, cold start 795 to 355 ms; no current launcher archive. | |
| Serial GC and early JVM flags | Avoid AppKit and numerous GC threads, bound memory | Proposed in the early stack; no Serial GC result recorded. Headless mode and heap bounds remain; G1 is current. | |
| Aggressive soft-reference expiry | Reduce retained compiler state and GC work | At 1 ms/MB ten sessions improved 100.2 to 112.3 checks/s in the early matrix, but the first check after idle rose from 340 to 731 ms. Default policy retained. | |
| Soft-reference expiry at 50 ms/MB | Check an intermediate policy | Early ten-session throughput 92.9 checks/s, wall 97 / 161 / 301 ms, pauses 7.8%; default soft-reference policy retained. | |
| Larger heap before request-cache release | Relieve old-generation pressure | Early 3 GB: 109.9 checks/s versus 100.2 at 2 GB; 4 GB with aggressive soft refs 119.1, resident 5178 MB. Later 3 GB gave no gain, so 2 GB stays. | |
| Forced young generation and survivor sizing | Reduce collection overhead | Early ten-session 50 to 70% young: 92.4 checks/s; survivors one third: 85.6 and 16.2% pauses. Worse than default G1 sizing. Later young-generation floor also gave no gain. | |
| ZGC | Try concurrent collection | Early 3 GB ZGC: 33.3 checks/s, wall 219 / 560 / 1307 ms at ten sessions. Dropped. | |
| Parallel GC | Try a throughput collector | Early 2 GB: 59.3 checks/s, wall 99 / 364 / 830 ms, pauses 39.7%. Dropped. | |
| Too few analysis threads | Test whether a smaller pool reduced overhead | Early 8 threads: 66.5 checks/s at ten sessions; 16 threads 112.3. Later 12/24 comparison is above. | |
| User-interactive or time-constraint scheduling; helpers spinning during checks | Try to avoid idle ramp without constant work | No change after idle. | |
| Most-recently-idle thread wakeups in a handwritten pool | Reuse hot threads and wake only startable jobs | Handoff 4.0 versus Java executor's 5.4 µs; no whole-check difference. Thread ownership moved to Java concurrency. | `9f88e22`, replaced by `1c3123f` |
| 16 or 24 repo-check threads instead of 8 | Speed up concurrent stops | No stop improvement; 24 raised concurrent file-check p90 from 112 to 283 ms during four stops. | `9f88e22` |
| Memory-mapped baselines | Avoid reading and copying baseline data | First 25 MB slice 33,278 versus 21,773 µs; new slice 109 versus 154 µs with all baselines mapped. Dropped. | |
| Duty-cycled busy thread | Keep cores fast with less CPU | Only continuous busy work retained the fast state; arithmetic results are above. | |
| Defer compiler diagnostics until findings need them | Diagnostics were 51.4% of typed detekt | Still 20 ms/check. Cost moved to rules: `UnreachableCode` 6.9% to 20.2%, `NoNameShadowing` 0.8% to 12.4%. Ten sessions 183.3 versus 171.0 checks/s was noise. | `43275aa`, reverted by `0e5ca29` |
| Look for rebuilt modules on every check | A rebuilt jar has to name a new kept session | About 900 file times per classpath at 7 to 10 µs each after a pause: 6 to 9 ms on a paced check. The worker looks after it answers instead. | |
| Full-time busy thread | Keep cores fast between events | Two paced sessions 53 to 28 ms, but 41 against 40 ms back to back and no gain at ten sessions. Cost one core while agents worked; removed. | `e3db719`, removed by `68ac4cd` |
| Young generation floor of 40%; heap 35 to 50% free | Reduce collection overhead without fixing initial heap | 867 checks, 41 ms, 162 young collections and 14 cycles; 860 checks, 40 ms, 150 young collections and 12 cycles. Neither adopted. | `b6a491d` |
| Pretouch | Fault in the heap at start | 997 checks in 40 s, 28 ms, 54 young collections, no cycles; ten sessions 3,286 in 30 s. Ready 0.65 s against 0.47 s, no gain; not adopted. | `b6a491d` |
| ZGC at 2 GB on the final build | Compare concurrent collection with G1 | 716 checks in 40 s, 50 ms, lint 49.3 ms, 3.1 GB resident; ten sessions 1,362 checks in 30 s. Cycles ran without pause; 3 GB not measured on this build. | `b6a491d` |

The removed busy-thread experiment also measured these paced workloads. The setting shown is historical, not supported:

Sessions pausing 0.5 to 1.5 s between checks (`bench/load.py --think-ms 1000`), without and with the former `ENTANGLER_KEEP_WARM_SECONDS=30`:

| Sessions | Wall p50 / p90 / p99 ms | With one thread kept busy | CPU cores, default and kept busy |
|---|---|---|---|
| 2 | 35 / 56 / 62 | 26 / 42 / 62 | 0.2, 1.2 |
| 6 | 40 / 80 / 97 | 31 / 75 / 96 | 0.6, 1.5 |
| 10 | 49 / 81 / 95 | 45 / 85 / 101 | 1.0, 2.0 |

Paced results depend on machine state. On a quieter machine two paced sessions measured 53 / 73 / 85 ms, 28 / 44 / 47 with `ENTANGLER_KEEP_WARM_SECONDS=30`, and 28 / 45 / 57 with an unrelated busy process: a quiet machine lets more cores slow down between checks.

## What is left

The feedback loop tolerates 50 ms: it adds 0.5% to the measured median agent step.

| Where | Size | Status |
|---|---|---|
| Files that refer to an uncompiled sibling in test source sets | 68 of 120 androidTest files, 20 of 120 unit tests get no type-aware findings | Next piece of work |
| The first checks of a worker's life | 2.5 s for the very first in a live session, 468 ms for the first dozen, 97 ms by the 24th, 33 ms by the 768th | Class loading, then JIT warm-up. The first edit's findings arrive with the next event or the stop. A burst of checks at start would hide it at the cost of CPU. Not done. |
| A check after a pause | 50 ms against 29 ms back to back | The machine's cores slow down when idle. The busy thread that hid it was removed. |
| Lint's K2 resolution of the file | 27% of lint | Intrinsic. Reusing it across edits of one file is a large piece of work. |
| Lint's setup per run | About 6% of lint | Small, inside lint's package |
| largeapp's `lint.xml` pattern | Up to 9.6% of lint on a file with many baselined incidents | One line in largeapp, the author's decision |
| ktlint's engine, detekt's per-rule walks, `NestedScopeFunctions` | CPU only: neither sets the time of a check | Patched classes ahead on the classpath are possible. Not being done. |
| The stop's `git status` | 197 ms | `core.fsmonitor` would bring it near 55 ms. The author's decision. |
| New sessions reopening jars | About 13% of a new session | IntelliJ's handler keeps 20 jars open. Not addressed. |

The `lint.xml` ignore under `all`, one regular expression, runs with `find()` against every incident message and path before baseline filtering. On a 376-character message it costs 121.8 µs and on a 115-character path 11.35 µs; `\.gradle.*caches` costs 0.27 and 0.06 µs. No repository config was changed.

Models now supply source-set coverage. Coverage and remaining sibling-source limitations are in [operating](../docs/operating.md#limits). Whether the event log should move to SQLite is also open. The MCP Kotlin SDK and supported `git worktree list --porcelain` discovery remain unbuilt.

## Tools

Benchmarks drive the worker's read-only `CHECK` socket request with synthetic content, leaving worktree files untouched. Profiling and machine probes inspect the worker or processor; scripts such as `jvm.sh` restart the worker.

| Script | Answers |
|---|---|
| `cycle.py <worktree>` | Steady analysis and per-analyzer timing; rotating through the module list builds new compiler sessions |
| `hooks.py <worktree> [--harness claude\|codex]` | Wall time of each hook of a session as the harness sends it, and the time inside the worker, with pauses between events |
| `analyzers.py <file>...` | Time inside each analyzer by repository and kind of file: the first check, after a pause and back to back |
| `load.py <worktree>` | Throughput, latency, slowdown against alone, CPU and memory for 1 to 10 sessions, back to back or with `--think-ms` |
| `stops.py <worktree>...` | Repo checks for 1 to 10 sessions stopping at once, alone or with `--busy` sessions checking files |
| `idle.py <file>` | What a check costs after the worker has been idle |
| `consistency.py <worktree>` | Whether analyses running at once give the same findings as each alone |
| `jvm.sh "<label>;<JVM options>;<threads>"` | `load.py` under different JVM settings and pool sizes |
| `threads.py` | Cores in use per kind of thread, from a native sample |
| `rules.py <worktree>` | What each lint detector, detekt rule and ktlint rule costs per check, from a profile taken while sessions check files |
| `coverage.py <worktree>` | How each analyzer fares on a sample of files from every source set: OK, DEGRADED, SKIPPED, with the reasons |
| `slices.py <worktree> ...` | Whether the baseline slices on disk equal the full baselines' entries, byte for byte |
| `git.py <worktree>` | What the git commands behind a hook cost in a worktree |
| `tasks.py <transcript directory>...` | How often agents ask Gradle for the tasks a synced model lists, by harness and task, from local Claude Code and Codex transcripts |
| `profile.sh`, `jfr_tree.py`, `jfr_owners.py` | JFR call trees per analyzer, and time by the code that owns it |
| `profile.sh lock-start`, `locks.py` | Time threads spend blocked, by the code that was waiting |
| `jfr_samples.py` | The parser of `jfr print` listings that the three readers above share |
| `Holders.java` | What keeps instances of a class alive, from a heap dump |
| `Cores.java`, `Ramp.java`, `pulse.py` | The machine alone: per-thread speed with N threads busy, and speed after idle |
| `./gradlew :worker:benchmark` | JMH: pool handoff, result store, baseline slices, file facts, version catalog, hook parsing |

## Environment

### Repository state

Git commands depend on the repository's object store. largeapp had several thousand packs and a quarter of a million loose objects; any command opening an object took 0.26 s. After `git repack -d -l --geometric=2 --write-midx`, there were 6 packs and no loose objects:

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

Git's macOS file watcher starts one `git fsmonitor--daemon` per worktree on first use and takes 6 MB resident. Status asks it what changed instead of stating each file. The measured 53 ms included 11.4 ms asking the daemon and 20 ms walking the cached directory tree, with no `lstat` calls. This is a repository setting; entangler does not enable it.
