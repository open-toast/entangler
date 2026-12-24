# entangler

Tells an AI coding agent, at the moment it edits a file, which static-analysis failures the edit introduces. One warm worker per machine hosts the repository's real analyzers and answers harness hooks in tens of milliseconds, without running Gradle for each check.

![An entangled pair: a rule over there and an edit right here, joined through entangler](docs/epr.svg)

Status: demo. largeapp is the only profile.

## Install

Requirements: macOS, JDK 27, access to the artifact repository for analyzer jars, and one built worktree of the target repository. JDK 25 or 21 can also start the worker; `status` warns if its JDK differs from the repository's build JDK. Type-aware analysis needs a generated lint model and compiled module outputs in some worktree.

Run these commands from the entangler checkout, using an absolute path for `<main checkout>`:

1. Build the worker and bridges and fetch analyzer jars:
   ```sh
   bin/entangler build
   ```
2. Register the repository and its worktrees:
   ```sh
   bin/entangler register <main checkout> largeapp
   ```
3. Confirm that the worker finds analyzer jars and built rule jars, then check a source file in the registered repository:
   ```sh
   bin/entangler status
   bin/entangler check <file>
   ```
   Check the per-analyzer outcomes and notes. A skipped type-aware check may mean that the module has no built lint model or classpath.
4. Install the harness integrations you use:
   ```sh
   bin/entangler install <main checkout> claude codex
   ```
   This adds Claude Code handlers to `.claude/settings.local.json` and Codex handlers to `.codex/hooks.json` in the main checkout, plus an `entangler` MCP server entry in `.codex/config.toml` in each existing worktree. Other handlers and settings are retained. Rerun installation to add the MCP entry to newly created worktrees.
5. Start an agent session and inspect its recorded activity:
   ```sh
   bin/entangler report
   ```
   The default mode is `on`. To observe analysis without sending findings or blocking stops, use `bin/entangler mode shadow`; return with `bin/entangler mode on`.

To remove the installed handlers and MCP entries, unregister the repository and stop the worker:

```sh
bin/entangler uninstall <main checkout>
bin/entangler unregister <main checkout>
bin/entangler stop
```

Uninstall preserves other harness settings. Stopping leaves the local state on disk. Commands that contact an absent worker start it automatically, except `stop`; `build` builds without starting it.

## Updating

```sh
bin/entangler update
```

This pulls the checkout with `git pull --ff-only`, stops the worker, rebuilds and starts it again. Installed harness handlers keep working.

The worker tells you when to run it. A build records the commit it was made from, and the worker compares that with `main` on the checkout's `origin` at most once an hour. While they differ:

- Each agent session shows one line when it starts: `entangler on main (<commit>) differs from this installation (<commit>)`, with the command above. The agent does not see it.
- `bin/entangler status` shows the same line.

A different commit counts even when the checkout is ahead of `main` or has diverged from it, and uncommitted changes are not tracked. There are no releases or version numbers. When `origin` cannot be reached, nothing is shown. A build made outside a git checkout records no commit and is never compared.

## Why

Share of static-analysis failures in a large project's pull request builds, by analyzer:

| Requirement | Design decision |
|---|---|
| Cover new and changed rules without maintaining per-rule guidance | Run the real analyzers and use their messages. |
| Find failures as early as possible without heavy local validation tasks | Keep analysis warm and start it from harness events, including before an edit is written. |
| Use the current worktree's rules wherever possible | Read its versions and configs; borrow missing build outputs from another worktree of the same repository. |
| Demo independently of largeapp, with no git hooks | Keep a separate repository, a repository profile and opt-in harness installation. |
| Share one executor safely while keeping RAM in the low gigs | Bound compiler sessions and heap, serialize access to each compiler session, and measure concurrent consistency. |
| Learn how often guidance fires and whether it is right | Record events and operational metrics. Comparison with PR build results remains unbuilt. |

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
| Baseline | A repository-maintained list of accepted findings that its analyzer suppresses. |
| Baseline slice | The entries in a repository baseline for one file. |
| Starting content | A file's content before the session changed it. Findings already present there are never reported. |

## What an agent experiences

| Event | Worker action | Added wait |
|---|---|---|
| First event | Record the repo checks' starting findings and warm the analyzers in the background | 0 |
| Read | Analyze at low priority and build the module's kept session | 0 |
| Model composes the edit | No action; the model spends 2 to 25 s writing | 0 |
| Before a Claude Code edit (`PreToolUse`) | Keep starting content, predict the edited content and start both analyses | About 5 ms |
| After the edit (`PostToolUse`) | Analyze the on-disk content, usually already cached; wait at most 400 ms | 35 to 85 ms with a kept session |
| Stop | Find shell edits with `git status`, recheck changed files and take the repo-check result; wait up to 20 s and block once with remaining findings | 200 ms when repo checks can be reused |

The tool result carries this context:

```text
This repository's static analysis reports problems this edit introduced. Fix them now.
<path>
  <line>:<column> <analyzer> <rule>: <message>
```

A blocked stop begins: "This repository's static analysis still reports problems your changes introduced. Fix them before finishing." Findings already in the starting content or already delivered to the session are withheld. A result that misses the 400 ms window arrives on a later tool call, prompt or stop. Lint findings wait for detekt with type resolution to compile the same content without errors, because lint cannot detect invalid input itself.

In 226 local agent transcripts covering 342 edits, the pause before an edit was 2.1 s at p10, 9.6 s at p50, 25.5 s at p90 and 60.4 s at p99. A 50 ms check adds 0.5% to the median step. That is fast enough for this loop; missing the reply window, source-set coverage and correctness in real sessions matter more to what the agent sees.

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
        CACHE[("Results<br/>Caffeine in front of SQLite")]
        LOG[("Event log")]
        METRICS[("Metrics<br/>hourly histograms in SQLite")]
    end

    subgraph REPO["Repository worktrees, read only"]
        SRC["Configs, baselines, version catalog"]
        OUT["Build outputs<br/>lint models, module jars and class directories, rule jars"]
    end

    CC --> HTTP
    CX --> SOCK
    CLI --> SOCK
    HTTP --> GUIDE
    SOCK --> GUIDE
    GUIDE --> SCHED
    GUIDE --> RC
    GUIDE --> LOG
    GUIDE --> METRICS
    SCHED --> METRICS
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

- Cache `findings = f(analyzer, rules, config, baseline, classpath, path, content)` by content hash so identical requests share work across sessions and worktrees. Caffeine holds results and in-flight runs in front of SQLite's protokt messages.
- Analyze proposed content from the hook so work can start before the write completes.
- Isolate analyzer versions in class loaders so their embedded Kotlin compilers do not collide. The two detekt modes share a loader for their version.
- Use a pool with lanes on `Executors.newFixedThreadPool` so Java manages threads while lanes protect kept sessions. Start the most urgent job whose lane is free; promote speculative work when a caller waits for it. ktlint and syntax-only detekt need no lane.
- Keep 12 sessions per type-aware analyzer, close them after 30 idle minutes and forget request files after each run so compiler caches cannot retain every edit.
- Name a kept session by everything it is built from, including when each module on its classpath was last built, so a rebuild gets a new session instead of stale types. The worker looks for rebuilds after it answers, because reading hundreds of file times would cost a paced check 6 to 9 ms.
- Slice repository baselines per file because detekt and lint read baselines from paths; streaming the matching entries avoids handing them the whole baseline on each check.
- Reuse repo-check results while the commit, index, differing files' sizes and modification times, untracked files and check jars are unchanged, so an unchanged stop avoids rerunning the checks.
- Record hourly metrics separately from the event log so real usage can be compared with synthetic benchmarks.
- Fail open on errors and timeouts so analysis cannot fail an agent tool call.
- Keep analysis writes under `var/` so registered worktrees remain inputs. Installation only adds local harness configuration; there are no git hooks.

## What it runs

| Check | Runs here as | Inputs from the worktree |
|---|---|---|
| Spotless (ktlint) | The ktlint rule engine. A file is clean when ktlint reports nothing and formatting leaves it unchanged. | `.editorconfig`, `ktlint-rules.jar` |
| detekt | detekt's analyzer on an in-memory file, with settings and rules kept between requests | detekt configs and baseline, `detekt-rules.jar`, compose rules for compose modules |
| detekt with type resolution | The same, inside an Analysis API session kept per module classpath | The above, plus the module's classpath from its AGP lint model |
| Android lint | Lint's command-line flow on a one-file project, with the compiler environment kept per module classpath | `lint.xml` files and baseline, `lint-checks.jar`, lint options and classpath from the lint model |
| Repo checks | The repository's own check classes, a job per check, slowest first. A worktree's last run answers until git reports a change. | The `repo-checks` distribution |

Analyzer versions come from the worktree's version catalog. Rule jars and lint models come from the session's worktree when it has built them, else from the most recently built worktree of the same repository. Another module of the repository is on a classpath as the jars its build made for the modules that depend on it, or as its class directories when it has compiled since. A detekt config the profile names and the worktree's commit lacks is left out, as that commit's own build would not use it.

Compared with the stock command-line entry points, 179 of 180 results agreed on 60 files from 60 modules, and 119 of 120 agreed in an older worktree. The difference is intentional: the detekt bridge ignores the sealed-inheritor compiler error caused by analyzing one file beside its module's compiled classes; these comparisons have not been rerun on the latest build.

See [operating](docs/operating.md) for commands, settings, stored data and limits, and the [performance record](bench/README.md) for measurements and attempted optimizations.
