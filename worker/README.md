# Worker

One JVM shares analysis across sessions and Gradle checkouts. `Main.kt` assembles transport, guidance, analyzers and workspace services. [Operating](../docs/operating.md) owns commands, settings, stored state and limits; [sync](../docs/sync.md) owns Gradle wiring.

## Transport: `transport`

| Entry | Client and behavior |
|---|---|
| Loopback HTTP | Claude Code tool and stop hooks. Accepts JSON POSTs with no `Origin` and a local `Host` |
| Unix socket | CLI requests, command hooks and Codex's persistent MCP connection |
| Launcher | Both harnesses' session-start hooks and Claude Code's prompt; starts an absent worker |
| MCP | Offers `static_analysis`, called by Codex hooks |

Both launchers use `/bin/dash`. Transport uses JDK classes; a file lock prevents two workers sharing one installation. Hook exceptions return an empty reply.

The socket accepts these requests:

```text
HOOK <harness>\n<hook JSON>
CMD <words>\n
CHECK <content length in bytes> <absolute path>\n<content>
```

A connection starting with `{` instead serves MCP JSON messages until disconnected. `CHECK` analyzes supplied content without changing the file and returns JSON timings. `CMD` splits its words at spaces up to the first tab and at tabs from there; the launcher sends paths after tabs, so a path may contain spaces.

## Guidance: `session` and `harness`

`HookEvent` translates harness input. `Guidance` serializes events within a session and keeps starting content, current analysis and delivered findings for each file.

| Event | Work |
|---|---|
| First sight of a checkout | Record `HEAD`, start baseline repo checks and warm the last analyzed file if known |
| Read | Start speculative analysis without adopting the file as edited |
| Before an edit | Save starting content; predict `Write`, `Edit` and `MultiEdit` content. Codex patches are not applied ahead of the edit |
| After an edit | Request needed syncs, analyze disk content and gather findings within the edit budget |
| After a shell command | Survey concerned checkouts in the background; adopt changed files when the session lock is available or at the next event |
| Before a shell command | Fold surveys and deliver findings; review repeated Gradle tasks against the branch's base |
| Prompt | Deliver late findings; give standing task guidance if a sync made it available |
| Stop | Survey all session checkouts, reread edited files, gather analysis and compare repo checks with their starting results |

A shell command concerns checkouts named by paths in it. If it names none, its first `cd` selects the checkout, relative to the command's directory; without a `cd`, that directory selects it. A `cd` outside every checkout selects none. Git's reflog distinguishes new commits from branch changes when surveying files.

Ordinary replies subtract starting findings and withhold ones already delivered. A stop can repeat unresolved findings and blocks only when `stop_hook_active` is false. A failed Spotless result withholds all findings for that snapshot; lint also waits for an OK typed-detekt result when one applies. After sync, changed wiring causes starting and current content to be analyzed again. Findings first delivered at a stop enter the event log and delivery metrics.

## Engine: `engine`

### Scheduling and results

A lane identifies mutable state that only one job may use at a time.

| Component | Mechanism |
|---|---|
| `Scheduler` | Plans analyzers in order: `lint`, `detekt-tr`, `detekt`, `buf`, `spotless`; shares identical in-flight runs |
| `Pool` | Fixed Java executor; under one lock, choose the most urgent queued job whose lane is free |
| Priority | Urgent requests over speculative work; promote queued work when an urgent request joins it |
| Compiler lanes | One per typed-detekt setup or lint environment; stock entry points use analyzer-wide lanes |
| Other analyzers | Syntax detekt and Spotless have no scheduler lane; buf starts a process per run |
| Speculation | Skip uncached speculative work when more than 48 jobs are queued |

Result keys hash the worker build stamp, analyzer, planned inputs, relative path and content. Planned inputs cover applicable jars, rules, configuration, baselines and classpaths. Equivalent worktrees can share results. Caffeine coalesces runs and fronts the SQLite store; failed results are discarded. Batched writes run on a separate thread and reads borrow connections. See [stored-state limits](../docs/operating.md#state-on-disk).

### Analyzer isolation and bridge contract

`Loaders` creates isolated URL class loaders with the platform loader as parent. Both detekt modes share loaders. A caller holds a loader while using it; each analyzer keeps the two classpaths it used last, repo checks three, and closes the least recently used beyond that once no caller holds it. `Hosted.ask` creates each bridge once per loader and sets the thread context loader for calls. Detekt and lint fall back to stock entry points after bridge failures; `verify` compares the paths for one request.

`bridge-protocol` defines type aliases over JDK types:

```kotlin
typealias Request = Map<String, Any?>
typealias Reply = Map<String, Any?>
typealias Bridge = java.util.function.Function<Request, Reply>
```

Only JDK values cross the loader boundary. The [detekt](../bridge-detekt/README.md#protocol), [lint](../bridge-lint/README.md#protocol) and [Spotless](../bridge-spotless/README.md#protocol) READMEs define request and reply fields.

| Kept state | Identity |
|---|---|
| Detekt setup | Mode, plugins, configs, default-config choice, classpath and JVM target |
| Lint environment | Classpath identity, including model and build stamps |
| Compiler sessions | Trim idle entries and then least recently used entries beyond the configured limit |

Rebuilt inputs name new sessions and results. Bridges clear request files and compiler caches between typed runs. Shared compiler helpers are [documented with detekt](../bridge-detekt/README.md#shared-compiler-helpers).

### Repo checks and baselines

- `RepoChecks` loads largeapp's check classes from `repo-checks/build/install/repo-checks/lib`. A repository without that distribution has no repo checks here.
- Each check gets a job on a separate pool, slowest from the preceding run first. A successful run is reused while tree state and check jars match.
- `TreeState` fingerprints `HEAD`, index changes, differing files' sizes and modification times, and untracked files. Committed content is read through one `git cat-file --batch` process per batch.
- `Baselines` searches baseline bytes for the target file and streams matching entries into a reusable slice. Files with no entries share an empty slice.

## Workspace: `workspace`

| Component | Responsibility |
|---|---|
| `Worktrees` | Find the closest git checkout with a root wrapper; group linked worktrees with their main checkout |
| `Wirings` / `Wiring` | Load synced build models and answer which project and analyzers cover a file |
| `Toolchain` | Fetch supported analyzer versions; prefer current-worktree artifacts, otherwise the most recently built copy in the same repository |
| `ModuleModels` | Find built lint models covering a file's source directory and assemble its compiler classpath |

Lint models supply source directories and test flags. Test fixtures are not test sources; non-main models add their compiled outputs beside main classes. Other modules use the jars their builds publish, falling back to class directories when jars are absent or older than Kotlin's `META-INF/*.kotlin_module` marker. The analyzed module's own classes remain directories.

`Wirings` and `ModuleModels` use `Refreshed`, backed by Caffeine's `refreshAfterWrite`: the first lookup reads synchronously; an older answer returns immediately and starts a background refresh. Wiring views refresh after a minute, classpaths after a second. A completed sync clears wiring views. The first lookup after a build can therefore use an older compiler session.

`Disk` remembers file attributes and content for a second. Fetched analyzers are stamped by directory modification time and size, with one attribute read per file; jars are listed again only when the directory changes. A tool is unavailable while being fetched.

## Metrics and update checks

[Operating](../docs/operating.md#metrics-store) defines the series and storage. `Scheduler` records planning, queue waits, execution and result sources; `Guidance` records delivery, late replies, surveys and task advice. Worker housekeeping trims sessions, records memory and flushes metrics.

`Updates` compares the build commit with `origin`'s `main` at most hourly, using `git ls-remote` with prompts disabled and a ten-second timeout. Failures keep the last answer; a new build prompts a fresh lookup. Differences appear in `status` and session notices while guidance is on. The [update command](../docs/operating.md#commands) builds beside the running worker before swapping distributions.

## Launcher JVM options

Options apply in order: `DEFAULT_JVM_OPTS`, `JAVA_OPTS`, `ENTANGLER_OPTS`. Later values for the same option win. `ENTANGLER_JAVA` selects the executable; otherwise discovery tries JDK 27, 25, 21, then `java` on `PATH`.

| Default | Purpose |
|---|---|
| `-Xms2g -Xmx2g` | Start at the heap limit to avoid repeated marking as the heap shrinks |
| `-XX:MaxMetaspaceSize=1g` | Bound analyzer class metadata |
| `-XX:G1PeriodicGCInterval=60000` | Allow idle collection |
| `-XX:G1IHOP=70` on JDK 27+, `-XX:InitiatingHeapOccupancyPercent=70` earlier; `-XX:-G1UseAdaptiveIHOP` | Fix G1's marking threshold |
| `-Djava.util.concurrent.ForkJoinPool.common.parallelism=2` | Limit compiler-cache upkeep threads |
| `-XX:+ExitOnOutOfMemoryError` | Exit on exhausted memory |
| `-Djava.awt.headless=true` | Run without a UI |
| JDK 24+: `--sun-misc-unsafe-memory-access=allow --enable-native-access=ALL-UNNAMED` | Allow analyzer dependencies' unsafe and native access |
| JDK 26+: `--enable-final-field-mutation=ALL-UNNAMED` | Allow reflective final-field mutation by dependencies |

No collector is explicitly selected; G1 is the measured default. JDK 27 enables compact object headers. [Benchmarks](../bench/README.md) record heap and collector experiments.
