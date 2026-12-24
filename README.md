# entangler

Tells an AI coding agent, at the moment it edits a file, which static-analysis failures the edit introduces. One warm worker per machine hosts the repository's real analyzers and answers harness hooks in tens of milliseconds, without running Gradle.

![An entangled pair: a rule over there and an edit right here, joined through entangler](docs/epr.svg)

The name is for spooky action at a distance: a rule defined far from a file acts on an edit to it, as measuring one particle of an EPR pair fixes the other.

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
| Lane | An analyzer's thread and priority queue. An analyzer handles one request at a time. |
| Bridge | A small jar loaded next to an analyzer's jars that keeps its compiler state alive between requests. |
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
        SCHED["Scheduler<br/>result cache, shared in-flight runs,<br/>urgent before speculative"]
        subgraph LANES["Lanes: one thread and one isolated class loader per analyzer"]
            KT["ktlint<br/>as Spotless runs it"]
            DL["detekt"]
            DT["detekt with type resolution<br/>kept compiler sessions"]
            LI["Android lint<br/>kept compiler environments"]
        end
        RC["Repo checks<br/>at the end of a turn"]
        WS["Workspace<br/>profile, worktrees, lint-model classpaths,<br/>sliced baselines, analyzer jars"]
        CACHE[("Result cache<br/>memory and disk")]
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
    SCHED --> KT
    SCHED --> DL
    SCHED --> DT
    SCHED --> LI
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
| Engine | `worker`, package `engine` | Scheduler, lanes, result cache, one adapter per analyzer, baseline slicing. |
| Workspace | `worker`, package `workspace` | Profiles, worktree discovery, classpaths from AGP lint models, analyzer and rule jar lookup. |
| Bridges | `bridge-ktlint`, `bridge-detekt`, `bridge-lint` | Run inside each analyzer's class loader. Rules, suppression, config and baseline matching stay the analyzer's own code. |

Design rules:

- A result is a pure function of analyzer, rules, config, baseline, classpath, path and content. It is cached by content hash in memory and on disk.
- Analyzers receive content from the hook, so a proposed edit is analyzed before it is written.
- Each analyzer has its own class loader, so analyzers that embed different Kotlin compilers do not collide.
- Fail open: an error or a timeout produces no message and never fails a tool call.
- Analysis reads registered worktrees and writes only under `var/`. There are no git hooks.

## What It Runs

| Check | Runs here as | Inputs from the worktree |
|---|---|---|
| Spotless (ktlint) | The ktlint rule engine. A file is clean when ktlint reports nothing and formatting leaves it unchanged. | `.editorconfig`, `ktlint-rules.jar` |
| detekt | detekt's analyzer on an in-memory file, with settings and rules kept between requests | detekt configs and baseline, `detekt-rules.jar`, compose rules for compose modules |
| detekt with type resolution | The same, inside an Analysis API session kept per module classpath | The above, plus the module's classpath from its AGP lint model |
| Android lint | Lint's command-line flow on a one-file project, with the compiler environment kept per module classpath | `lint.xml` files and baseline, `lint-checks.jar`, lint options and classpath from the lint model |
| Repo checks | The repository's own check classes, once per worktree at the end of a turn | The `repo-checks` distribution |

Analyzer versions come from the worktree's version catalog. Rule jars and lint models come from the session's worktree when it has built them, else from the most recently built worktree of the same repository.

The detekt and lint bridges were compared with each tool's stock command-line entry point on 60 files from 60 modules, with and without baselines, and matched on all 60. `bin/entangler detekt verify` and `bin/entangler lint verify` run both paths on every request and log any difference.

## Hook Flow

1. First event of a session: record what the repo checks report before the session changes anything, and warm the analyzers.
2. Read: analyze the file at low priority, so its results are cached before an edit.
3. Before an edit: keep the on-disk content as the file's starting content, compute the content the edit will produce (Claude Code), and start analyzing both.
4. After a tool call: analyze what is on disk (a cache hit when step 3 predicted it), wait up to 400 ms, and report findings that are new relative to the starting content and not yet reported. Slower results go out with a later reply.
5. Stop: find files changed through the shell, re-analyze every changed file, run the repo checks and wait up to 20 s. Findings the session introduced block the stop once, with the list.

Lint findings are held back unless detekt with type resolution compiled the same content without errors, because lint cannot tell that its input did not compile.

`bin/entangler mode shadow` analyzes and logs without telling the agent anything. `bin/entangler report` summarizes the event log.

## Speed and Memory

Warm worker on Corretto 27, Apple M5 Max. One 187-line Kotlin file, changed on each of 80 rounds, all analyzers in parallel:

| Analyzer | p50 | p90 |
|---|---|---|
| ktlint | 14 ms | 20 ms |
| detekt | 9 ms | 12 ms |
| detekt with type resolution | 46 ms | 63 ms |
| Android lint | 46 ms | 54 ms |
| Wall, all four | 51 ms | 66 ms |

Lint through its stock entry point takes 194 ms on the same file. Unchanged content is answered from the cache.

Heap is capped at 2 GB and metaspace at 1 GB. With all four analyzers warm the worker used 729 MB of heap and 605 MB of metaspace. Each type-aware analyzer keeps at most 3 compiler sessions, the worker returns free heap while idle, and it exits after 120 idle minutes.

## Use

Requirements: macOS, JDK 27 (25 or 21 also start, and `status` warns when the worker's JDK differs from the repository's build JDK), access to the artifact repository, and one built worktree of the repository. A module gets type-aware analysis once some worktree has generated its lint model and compiled it.

```sh
bin/entangler build                                  # worker, bridges and analyzer jars
bin/entangler register <main checkout> largeapp   # serve this repository and its worktrees
bin/entangler status                                 # worker, analyzers and rule jars found
bin/entangler check <file>...                        # run every analyzer on these files now
bin/entangler install <main checkout> claude codex   # point the harnesses at the worker
bin/entangler mode on|shadow|off
bin/entangler report
bin/entangler uninstall <main checkout>
bin/entangler stop
```

`install` writes hook handlers to `.claude/settings.local.json` and `.codex/hooks.json` in the main checkout and an MCP server entry to `.codex/config.toml` in each worktree. `uninstall` removes exactly those entries.

Any command starts the worker when it is not running. Its state lives under `var/`: registered repositories, analyzer jars, the result cache, logs and the token that Claude Code hook URLs carry.

## Limits

- Type-aware analyzers cover `main` and unit-test source sets. `testFixtures` and `androidTest` source sets, and dependencies on another module's test fixtures, are not resolved yet.
- A file that does not compile against the last built classpath yields no type-aware findings. An edit that depends on another file changed in the same session is in this group, because analyzers do not receive the session's other changed files yet.
- A kept session does not notice class outputs rebuilt on disk until the module's lint model changes.
- Java sources go through lint's stock entry point.
- XML resources, PR size, dependency and feature-flag checks, compile errors and test failures are not covered.
- The event log records what fired. Scoring it against PR build results is not built.
