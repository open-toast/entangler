# Worker

One JVM serves every git checkout on the machine that has a Gradle wrapper at its root. Analysis reads worktrees and writes scratch, results and telemetry under entangler's `var/`. Installation separately writes each harness's settings. See [operating](../docs/operating.md) for commands and limits.

## Transport: `transport`

| Entry | Use | Reason |
|---|---|---|
| Loopback HTTP | Claude Code `http` hooks. Refuses what a web page could send: a request that names an origin, carries no JSON or names another host | Answer hooks without starting a process per event |
| Unix socket | Codex MCP through `bin/entangle-mcp`, CLI and line requests | Share the same worker across clients |
| Launcher | Session start in both harnesses and Claude Code's prompt, as `command` hooks | Start a worker that is not running; Codex has no MCP connection yet at session start |
| Line protocol | `HOOK`, `CMD`, `CHECK <bytes> <path>` | Carry hook JSON, commands and synthetic file content |

Transport uses JDK classes. A process lock prevents two workers using one installation. Hook errors fail open so analysis cannot fail an agent tool call.

## Guidance: `session` and `harness`

- `harness` translates agent-runtime events into reads, proposed edits, completed edits, prompts and stops.
- `session` keeps each file's starting content, current content and delivered findings. Comparing starting and current results reports only problems introduced by the session.
- Reads start speculative analysis. Before an edit, guidance keeps starting content and predicts the edited content so analysis can overlap the write.
- After an edit, guidance waits up to the edit budget. Late findings can leave with a later event. Lint findings wait for typed detekt's compile verdict for the same content.
- A session keeps a record of each checkout it works in: the one it was started in, the ones its edits are in and the ones its shell commands name. A command that names none concerns the checkout it changes into, or else the one it runs in, and none when it changes into a directory outside every checkout. The main checkout and linked worktrees are treated alike.
- After a shell command, each checkout it concerns is looked at off the event's thread: files that differ from the commit, and files changed by commits made there since the last look, read from git's record of where HEAD has been. What a file held before becomes its baseline. The result is folded in when the look ends or at the next event, whichever is first.
- Before a shell command, finished looks are folded in and their findings handed over. If the command asks Gradle for tasks that only repeat analyzers, the analyzers those tasks repeat run on the files the branch changes, against their content where the branch left the default branch, and the agent is told the result. The command runs as written.
- Stop looks at every checkout the session worked in, rechecks changed files and uses the repo-check result. Remaining findings block once, avoiding an endless stop loop.
- Session state expires after 12 idle hours. The event log records guidance separately from aggregate metrics so individual events remain inspectable.

## Engine: `engine`

### Scheduler, pool and lanes

A lane names compiler state only one job may use at a time. Different lanes can run concurrently.

| Component | Mechanism | Reason |
|---|---|---|
| Scheduler | Plans each analyzer, slowest first; joins identical in-flight runs | Avoid duplicate analysis and start the longest work early |
| Priority | Urgent replies over speculative reads; promote a queued read when a caller needs it | Speculation must not delay an edit reply |
| Pool | Lanes over `Executors.newFixedThreadPool`; `running` and `startable` queues under one lock | Let Java own threads while choosing the most urgent job whose lane is free |
| Type-aware lanes | One per kept compiler session | Protect mutable compiler state without serializing unrelated modules |
| Spotless and syntax detekt | No lane on the bridge path | Their requests can overlap |
| buf | No lane; each run starts the build's buf executable | A process holds no state between requests |
| Backlog | Skip speculative work beyond 48 queued jobs | Bound work done ahead of need |

The default pool is four thirds of available processors, bounded from 2 to 32. Short analyses can share busy processors rather than wait behind long ones. Repo checks use a separate pool so their concurrency can be controlled independently.

### Result cache and store

- A result key hashes the worker build stamp, analyzer, planned inputs, relative path and content hash. Planned inputs include analyzer jars, rules, configuration, baseline and classpath as applicable. Identical content can reuse results across sessions and equivalent worktrees without reusing an answer from different inputs.
- Caffeine holds 4,000 results and in-flight futures. Completed results also live as protokt messages in SQLite, bounded to 200,000 rows and expired after 14 unused days by default.
- Writes are batched on a separate thread; read connections are borrowed rather than serialized through one reader. Disk persistence stays outside the analysis pool's main work.

### Analyzers and compiler sessions

Each analyzer version has an isolated class loader so embedded Kotlin compilers do not collide. Both detekt modes share their version's loader. Bridges keep compiler state between requests; detekt and lint fall back to their stock entry points when a bridge fails, and `bin/entangle verify` compares both paths on a file.

| Kept state | What names it | Reason |
|---|---|---|
| Detekt setup | Mode, plugins, configs, default-config choice, classpath identity and JVM target | Reuse rules and compiler setup only for equivalent inputs |
| Lint environment | Classpath identity, including model inputs and build stamps | Retain resolved libraries while noticing rebuilt modules |
| Type-aware session limits | 12 per analyzer; close after 30 idle minutes, then least recently used beyond the limit | Bound retained compiler state |

Classpath identity includes when the module and its dependencies were built. Changed inputs name new sessions and results. Request files and compiler caches are cleared after runs so retained sessions do not retain every edit. See the [detekt](../bridge-detekt/README.md), [lint](../bridge-lint/README.md) and [Spotless](../bridge-spotless/README.md) bridge protocols.

### Repo checks and baselines

| Work | Mechanism | Reason |
|---|---|---|
| Repo checks | Load the repository's own check classes; one job per check, slowest first, on a separate pool | Preserve check behavior while overlapping independent checks |
| Reuse | Keep a run while commit, index, differing files' sizes and modification times, untracked files and check jars match | Avoid rerunning checks for an unchanged worktree |
| Committed content | One `cat-file --batch` process for shell-changed files | Avoid paying object lookup in a process per file |
| Baseline slices | Search baseline bytes for one file; stream its entries with `FileChannel.transferTo`, write once; share an empty slice | Detekt and lint require paths, but need only that file's accepted findings |

## Workspace: `workspace`

- A [sync](../docs/sync.md) reads from Gradle which task covers a file and its configs, baseline, rule jars, versions and model locations. `Wirings` stores that per state of a build's logic and `Wiring` answers for one worktree. The repo-check adapter's paths are the only repository-specific ones in the code.
- A file belongs to the closest git checkout above it, and only when that has a Gradle wrapper at its root. A linked worktree belongs to the repository of its main checkout, whose other worktrees are found from git's bookkeeping. Build-output lookup prefers the current worktree; missing artifacts can come from another built worktree of the repository.
- The file's owning module is the nearest synced project above it. Lint models list their own source directories and test-source flags; the model naming the file's source directory supplies its classpath. No source-set regex list is needed. Test fixtures are not test sources.
- Non-main models add their compiled classes, when present, beside main classes. The synced lint model directories of the module are the ones considered, the usual variant's first.
- Other modules use the jars their builds made for dependents. If a newer `META-INF/*.kotlin_module` shows compilation since the jar, use class directories instead. The analyzed module's own classes remain directories. This avoids repeated directory listings during new compiler setup.
- Model choice, jar choice and rebuild stamps are refreshed after replies, at most once a second. Hundreds of file-time reads become slower after a pause, so they stay off the request path. The first check after a build may use the previous session.
- A fetched analyzer is named by its directory's modification time and size, which change when a jar is added or removed. Planning a check reads that once per analyzer, not once per jar.
- A Java-only recompile is noticed when its jar is rebuilt. New output directories join the classpath once they exist.

## Metrics and update checks

| Series | Question it answers |
|---|---|
| `hook µs`, `plan µs`, `analysis µs`, `wait for a thread µs` | Is delay in hooks, planning, analyzers or scheduling? |
| `requests` | How often do memory, shared runs, disk, execution or skips answer? |
| `sessions built\|<analyzer>\|<reason>\|<need>` | Why is setup repeated, and is an edit waiting? Reasons: `first use`, `inputs changed`, `closed idle`, `evicted`; need: `waited on`, `ahead of need` |
| `edit replies\|complete`, `edit replies\|late\|<analyzers>` | How often do findings miss the edit reply, and which analyzers remain? |
| Urgent gaps, queue depth, active sessions, content size | How does real usage differ from benchmark traffic? |
| Stop tree/repo-check timings, findings told, heap and GC | What delays stops, what guidance leaves, and what resources it takes |

Metrics are hourly compressed HdrHistograms in SQLite, retained 400 days by default. Recording updates memory; housekeeping flushes every 30 seconds and shutdown flushes again. Aggregate metrics stay separate from the event log. Exact series and queries are in [operating](../docs/operating.md#metrics-store).

A build records its commit. The update check compares it with `origin`'s `main` at most hourly, using `git ls-remote` with prompts disabled and a ten second limit. Failures keep the last answer. `var/update.json` ties the answer to the build; a new build triggers a fresh lookup. Differences appear in `status` and once per agent session as a notice to the person. Mode `off` suppresses session notices. `bin/entangle update` pulls with `--ff-only`, stops, builds, starts and writes the installed hooks again.

## Launcher JVM options

`bin/entangle` applies `DEFAULT_JVM_OPTS`, then `JAVA_OPTS`, then `ENTANGLER_OPTS`. Later values override earlier values for the same option. `ENTANGLER_JAVA` selects the executable; otherwise the launcher tries JDK 27, 25, 21, then `java` on `PATH`.

| Default | Reason |
|---|---|
| `-Xms2g -Xmx2g` | Keep the heap at its limit so shrinking does not leave it continually at the marking threshold |
| `-XX:MaxMetaspaceSize=1g` | Bound class metadata retained by analyzer loaders |
| `-XX:G1PeriodicGCInterval=60000` | Allow periodic collection during idle time |
| `-XX:G1IHOP=70` on JDK 27, `-XX:InitiatingHeapOccupancyPercent=70` earlier; `-XX:-G1UseAdaptiveIHOP` | Start G1 marking at a fixed occupancy; the adaptive threshold otherwise keeps marking around retained compiler state |
| `-Djava.util.concurrent.ForkJoinPool.common.parallelism=2` | Limit threads awakened for Analysis API cache upkeep |
| `-XX:+ExitOnOutOfMemoryError` | Exit an exhausted worker so a later request can start another |
| `-Djava.awt.headless=true` | Run compiler infrastructure without a UI |
| On JDK 24+: `--sun-misc-unsafe-memory-access=allow --enable-native-access=ALL-UNNAMED` | Permit analyzer dependencies' unsafe and native access |

The defaults do not select a collector explicitly. G1 remains the default; compact object headers are enabled by JDK 27 itself. Pretouch and ZGC were measured and not adopted; see the [performance record](../bench/README.md).
