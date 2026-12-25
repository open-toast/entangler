# Worker

One JVM per machine, shared by every agent session and every checkout. `Main.kt` wires together the parts below. Commands and settings are in [bin](../bin/README.md); how the Gradle build is read is in [sync](../sync/README.md).

## Transport: `transport`

| Entry | Used by |
|---|---|
| Loopback HTTP | Claude Code's tool and stop hooks. Only a JSON POST with a local `Host` and no `Origin` is accepted |
| Unix socket | The launcher, for commands and command hooks, and Codex's MCP connection |
| MCP | One tool, `static_analysis`, which Codex's hooks call over a connection that stays open |

Session-start hooks and Claude Code's prompt hook go through the launcher, because only the launcher can start a worker that is not running. A lock file keeps a second worker from starting in the same installation. A hook that throws gets an empty reply.

The socket takes three kinds of request:

```text
HOOK <harness>\n<hook JSON>
CMD <words>\n
CHECK <content length in bytes> <absolute path>\n<content>
```

A connection whose first byte is `{` is an MCP session instead. `CHECK` analyzes the content it is given without touching the file and replies with JSON that includes timings; the benchmarks use it. `CMD` words are separated by spaces up to the first tab and by tabs after it. The launcher sends paths after tabs, so a path can contain spaces.

## Guidance: `session`, `harness`

`HookEvent` turns each harness's hook input into one shape. `Guidance` handles a session's events one at a time. For every file it remembers the baseline (the content when the session first saw it), the latest analysis and the findings already reported.

| Event | What happens |
|---|---|
| First event in a checkout | Record `HEAD`, start the baseline repo checks, and warm the analyzers on the last file analyzed in that repository |
| Read | Analyze the file in case an edit follows. Reading does not make it a changed file |
| Before an edit | Take the current content as the baseline and analyze the content that `Write`, `Edit` or `MultiEdit` is about to produce. A Codex patch is not applied ahead of the edit |
| After an edit | Start a sync if the file's build needs one, analyze the file as it is on disk, and reply with new findings within `ENTANGLER_EDIT_WAIT_MS` |
| After a shell command | Look for changed files in the checkouts the command concerns, in the background |
| Before a shell command | Report findings from earlier shell changes, and add the note about Gradle tasks described below |
| Prompt | Report findings that arrived late, and give the session-start guidance if a sync has only now made it available |
| Stop | Look for changed files in every checkout the session touched, read edited files again, wait for analysis and compare the repo checks with their baseline |

A shell command concerns the checkouts whose paths appear in it. If none do, it concerns the checkout its first `cd` enters (none, when that is outside every checkout), or with no `cd` the one it runs in. Uncommitted files found this way count as the session's changes and are compared with their committed content. So do commits the session makes; the reflog tells a commit from a checkout, pull, rebase or reset, which do not count.

What gets reported:

- A reply holds the findings that the current content has and the baseline did not, minus the ones already reported.
- A stop lists every finding still outstanding, whether reported before or not, and holds the turn only once (when `stop_hook_active` is false).
- If Spotless fails on the content, nothing is reported for it. A file with conflict markers, or one a command is partway through rewriting, is not source yet.
- A degraded analysis reports nothing. detekt with type resolution is degraded when the content has compiler errors, and lint's findings are then withheld too, because lint cannot tell that its input did not compile.
- When a sync changes which analyzers cover a file, its baseline and current content are analyzed again.

### Gradle tasks

An analyzer task is a Gradle task that only runs these analyzers, such as `detekt` or `spotlessCheck`. The session-start guidance lists the ones the build has and asks the agent not to run them, or an umbrella task such as `check` that includes them.

A command that asks for one anyway still runs unchanged. The reply adds what the analyzers find in every source file the branch changes against its base on `origin`'s default branch, whichever projects the command names, so the agent can leave the task out next time. Each task is judged on its own, and the reply leaves a task out when:

- the branch changes one of its inputs that the analyzers do not cover,
- an analyzer could not check one of the files, or
- the branch changes more than 400 source files, or 40 for a type-aware task.

## Engine: `engine`

### Scheduling and results

| Part | What it does |
|---|---|
| `Scheduler` | Plans each analyzer that covers the file, in the order `lint`, `detekt-tr`, `detekt`, `buf`, `spotless`. Identical requests share one run |
| `Pool` | A fixed-size Java executor that picks the most urgent queued job whose lane is free |
| Lanes | A lane is state that only one job may use at a time: each detekt type-resolution setup and each lint environment is one. Syntax-only detekt and Spotless have none, and buf starts a process per run. The stock entry points, used after a bridge fails, run one at a time per analyzer |
| Priorities | A hook waiting for an answer is urgent, and analysis started before anything waits for it is speculative. A speculative job turns urgent when a hook starts waiting for it. Speculative work that is not cached is skipped while more than 48 jobs are queued |

A result is keyed by a hash of the worker build, the analyzer, its planned inputs (jars, rules, configuration, baseline and classpath), the file's relative path and its content, so worktrees with the same inputs share results. Caffeine keeps 4,000 results in memory in front of a SQLite store of at most 200,000 rows. Writes are batched on their own thread, reads borrow a connection, and failed results are not stored.

### Class loaders and bridges

`Loaders` gives each tool classpath its own URL class loader with the platform loader as its parent. The two detekt modes share one. An analysis holds its loader while it runs. Each analyzer keeps the two classpaths it used last, and repo checks three; older loaders are closed once nothing holds them.

A bridge is a class inside the tool's loader that the worker calls through [bridge-protocol](../bridge-protocol/README.md): [detekt](../bridge-detekt/README.md), [lint](../bridge-lint/README.md) and [Spotless](../bridge-spotless/README.md). `Hosted.ask` creates each bridge once per loader. If the detekt or lint bridge fails, the analyzer falls back to the tool's stock entry point, and `verify` runs both and compares them.

| Cached compiler state | Keyed by |
|---|---|
| detekt setup | Mode, plugins, configs, default-config choice, classpath and JVM target |
| Lint environment | Classpath, including the timestamps of lint models and build outputs |

Each type-aware analyzer keeps up to `ENTANGLER_SESSIONS` of these, closing idle ones first and then the least recently used. A rebuilt module changes the key, so it gets a new session and new results.

### Repo checks

The host project's whole-repository checks, which its own build can run as `repo-checks ci repo-check`. They are the one thing here that is not discovered through sync: `RepoChecks` names largeapp's path and classes directly.

- It looks for `repo-checks/build/install/repo-checks/lib`, the output of `./gradlew -p build-tools installDist`, in the worktree and otherwise takes the most recently built copy in the repository's other worktrees. The worker never builds it, and a repository without it has no repo checks.
- The jars load in their own class loader. `RepoCheckList.CHECKS` is read by reflection, and each check's `run(CheckContext, Path)` is called with the worktree's root. A check that needs network access is not in that list.
- Each check is a job on a separate pool (`ENTANGLER_REPO_CHECK_THREADS`), slowest first by its last run, because a run ends when its slowest check does.
- A violation becomes a finding whose rule is the check's name and whose message ends with the check's fix text. It has no file or line.
- A session's first event in a checkout starts a baseline run. A stop compares a current run with it and reports only violations the baseline did not have.
- A run answers for a worktree until its `HEAD`, working tree or the check jars change.

### Baselines and git

- detekt and lint each take a baseline file, and the repository's are large. `Baselines` searches a baseline's bytes for the file being analyzed and writes the matching entries to a small baseline that is reused. Files with no entries share one empty slice.
- `TreeState` fingerprints a worktree from `HEAD`, the index, the size and modification time of each differing file, and the untracked files.
- Committed content is read through one `git cat-file --batch` process per batch of files.

## Workspace: `workspace`

| Part | What it does |
|---|---|
| `Worktrees` | Finds the closest git checkout above a file that has `gradlew` at its root, and groups linked worktrees with their main checkout |
| `Wirings`, `Wiring` | Load the synced model and answer which project and which analyzers cover a file |
| `Toolchain` | Fetches the analyzer versions the build asks for, which needs access to the build's repositories, and finds build outputs: in this worktree first, otherwise the most recently built copy in another worktree of the repository |
| `ModuleModels` | Finds the built lint model that covers a file's source directory and puts together the compiler classpath |

A lint model names a module's source directories and says which hold test sources. Test fixtures do not count as test sources. The classpath is the module's own class directories, the compiled main classes too when the file is in another source set, and every other module as the jar its build produced. A module with no jar, or with a jar older than its `META-INF/*.kotlin_module` marker, goes on as class directories instead.

`Wirings` and `ModuleModels` cache their answers with `Refreshed`, which is Caffeine's `refreshAfterWrite`: the first lookup reads, later ones return the cached answer and refresh it in the background once it is older than a minute for wiring or a second for classpaths. So the first check after a rebuild can still run on the previous compiler session. A finished sync clears the cached wiring.

`Disk` caches file attributes and content for a second. A fetched analyzer is identified by its directory's modification time and size, and its jars are listed again only when the directory changes. An analyzer that is still being fetched counts as unavailable.

Type-aware analysis needs a built worktree. `bin/entangle status` lists the build outputs it found, and `bin/entangle check <file>` says what is missing for that file.

## State on disk

Paths are relative to the installation.

| Path | What it holds |
|---|---|
| `build/dist/` | The worker, bridge and sync jars and the sync init script. `build/dist/commit` is the commit they were built from |
| `build/dist.next/` | An update while it builds, then the previous build |
| `var/run/worker.sock`, `var/run/worker.lock` | The Unix socket and the lock that allows one worker |
| `var/port` | The HTTP port Claude Code's hooks use |
| `var/mode` | The mode |
| `var/update.json` | The last answer about a newer version |
| `var/tools/` | Fetched analyzer jars |
| `var/sync/` | [Synced models](../sync/README.md#which-model-a-worktree-uses) |
| `var/cache/results.sqlite` | Stored results, encoded with protokt. Unused rows expire after `ENTANGLER_RESULT_DAYS` |
| `var/cache/lint/` | Lint's own cache |
| `var/metrics/metrics.sqlite` | Metrics |
| `var/log/worker.log` | Starts, errors, bridge fallbacks, syncs and fetches |
| `var/log/worker.out` | Output of the JVM and the analyzers |
| `var/log/sync.log`, `var/log/fetch.log` | Gradle's output from syncs and analyzer fetches |
| `var/log/events.jsonl`, `var/log/events.1.jsonl` | The event log and the one before it. It rotates at 64 MB |
| `var/tmp/` | Baseline slices, one-file lint projects and sync scratch. The first two are cleared at start |

An agent session is forgotten after 12 idle hours.

`install` writes outside the installation:

| Path | What it holds |
|---|---|
| `~/.entangler` | A link to the installation, so hook definitions read the same on every machine |
| `settings.json` in `~/.claude` and every `~/.claude-*` | Command hooks for session start and prompt, HTTP hooks for tool use and stop |
| `hooks.json` in `~/.codex` and every `~/.codex-*` | A command hook for session start and `mcp_tool` hooks for the rest |
| `config.toml` in the same Codex directories | The `entangler` MCP server, between `# >>> entangler` and `# <<< entangler` |

Everything else in those files is left as it was.

## Metrics

The worker records its own timings so that real use can be compared with the benchmarks. A series is a name and its dimensions joined by `|`, for example `analysis µs|lint|OK|kept session`. Each series has one HdrHistogram per hour in SQLite, with two significant digits. Recording only touches memory; a flush runs every 30 s and at shutdown.

```sh
bin/entangle metrics 6
```

That merges the last six hours and prints count, mean, p50, p90, p99 and maximum for each series, with `µs` series shown in milliseconds.

| Series | What it measures |
|---|---|
| `hook µs` by harness and event | Time inside the worker for a hook, without transport or process starts |
| `analysis µs` by analyzer, outcome and whether the compiler session was cached | Analyzer run time, including building a compiler session |
| `plan µs` by analyzer | Working out an analyzer's inputs before it runs |
| `wait for a thread µs` by analyzer and priority | Time queued |
| `requests` by analyzer and source | Whether an answer came from memory, a shared run, disk or a new run, or was skipped |
| `sessions built` by analyzer, reason and need | Why a compiler session was built (`first use`, `inputs changed`, `closed idle`, `evicted`) and whether a hook was waiting for it |
| `edit replies\|complete`, `edit replies\|late\|<analyzers>` | Whether analysis finished within the reply after an edit |
| `gap before an urgent check ms`, `jobs waiting at an urgent check` | How idle or how backed up the worker was |
| `sessions active within a minute`, `content bytes` | Load |
| `tree state after a shell command µs`, `tree state at stop µs` | Git scanning |
| `repo checks at stop µs` by `ran` or `reused` | Repo checks |
| `findings told` by analyzer | Findings reported per event |
| `gradle tasks` by verdict | Requests for analyzer tasks |
| `heap used MB`, `collecting ms per half minute` | Heap and collection time while hooks are active |

To read the store directly:

```sh
sqlite3 -readonly var/metrics/metrics.sqlite \
  'SELECT hour, name, count, mean, highest FROM series ORDER BY hour DESC, name;'
```

`hour` is the Unix epoch hour and `(hour, name)` is the primary key. Percentiles over a window have to come from merging the `histogram` blobs, which is what the command does; averaging hourly percentiles gives the wrong answer.

## Update check

`Updates` compares the build's commit with `main` on `origin` at most once an hour, using `git ls-remote` with prompts off and a ten-second timeout. A difference shows up in `status` and as a one-line notice at the start of a session. A failed lookup keeps the last answer.

## Limits

| Area | Limit |
|---|---|
| Checkouts | A git checkout needs `gradlew` at its root. A nested build with its own wrapper is ignored |
| First use | The first changed file in a checkout that has not been synced starts Gradle there in the background. Findings start when the sync finishes |
| Worker start | The first prompt of any session starts the worker, whether or not the session is in a Gradle checkout |
| Codex | Restarting the worker drops Codex's MCP connection, and an open Codex session has no hooks until it is restarted. A changed hook has to be trusted again in each Codex home. Session-start guidance arrives with the first turn |
| File types | Shell changes are picked up for `.kt`, `.kts`, `.java`, `.proto` and `.toml`, at most 40 files at a time. Files over 1,000,000 bytes and files under `build/` are ignored |
| Shell changes | Analysis starts after the command finishes, so findings arrive with a later event |
| Git operations | During an unfinished merge, rebase, cherry-pick or revert, shell changes are not picked up, Gradle tasks get no note and repo checks do not run |
| Classpaths | Sibling source files that have not been compiled are not passed to the analyzers, so a file that uses one gets degraded type-aware results |
| Rebuilds | A recompilation that changes only Java is noticed when the module's jar is rebuilt |
| Lint | A detector that reads the module directory sees a one-file project. Java files go through lint's stock entry point |
| Repo checks | A check that lists files through git misses a new file until it is added |
| Not covered | Lint on XML resources, compilation and tests |

[Sync](../sync/README.md#limits) has its own limits, and the [performance record](../bench/README.md#what-is-left) lists what is still slow.
