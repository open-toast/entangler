# entangler

Tells an AI coding agent which static-analysis failures its edit introduces, while it is editing. One warm worker per machine runs the repository's real analyzers without invoking Gradle for each check.

![An entangled pair: a rule over there and an edit right here, joined through entangler](docs/epr.svg)

Status: demo, tried on largeapp.

## Install

Requires macOS and JDK 27.

```sh
bin/entangle install
```

The first run builds entangler. It then works in every git checkout with a Gradle wrapper at its root. Claude Code needs no additional setup. When Codex next opens, choose `Trust all and continue` for the hooks, once in each Codex home. `bin/entangle report` shows what sessions were told.

To remove it:

```sh
bin/entangle uninstall
bin/entangle stop
```

## Updating

```sh
bin/entangle update
```

Pulls, builds beside the running worker, swaps the build in and writes the installed hooks again. The worker is down for about a second. When an update changes a hook, Codex asks about it the next time it opens: trust it again. The worker compares its build commit with `main` on `origin` at most once an hour.

## Why

Share of static-analysis failures in a large project's pull request builds, by analyzer:

## How it works for an agent

Hooks are events sent by the agent harness. A session follows edits and shell commands across checkouts, including linked worktrees. The first changed file in an unsynced checkout starts a background [sync](docs/sync.md) to read the build's analysis wiring.

Claude Code hook wall times, measured 2026-12-25 on an Apple M5 Max with JDK 27, across 12 sessions editing one largeapp file each:

| Step | What the worker does | Wall p50 | p90 |
|---|---|---|---|
| Session start | Records starting repo-check results and tells the agent which Gradle tasks the analyzers repeat | 99.9 ms | 110.3 ms |
| Prompt | Delivers late findings and, if sync finished after session start, the task guidance | 75.5 ms | 78.8 ms |
| Read | Starts speculative analysis | 7.1 ms | 8.3 ms |
| Before an edit | Keeps starting content and analyzes the proposed content | 6.8 ms | 8.8 ms |
| After an edit | Waits for analysis and returns new findings | 38.6 ms | 92.6 ms |
| Before a shell command | Delivers findings from earlier shell edits | 3.4 ms | 3.6 ms |
| After a shell command | Starts looking for changed or committed files | 3.0 ms | 3.5 ms |
| Before a shell command that asks Gradle for tasks the analyzers repeat | Reports what the branch introduces | 243.0 ms | 247.0 ms |
| Stop, after the session changed a file | Rereads changed files and runs repo checks; blocks once with unresolved findings | 805.5 ms | 854.1 ms |
| Stop again with nothing changed since | Reuses repo checks after reading the worktree's state | 212.0 ms | 214.0 ms |

Every event has a 2 s pause before it except the reply after an edit, which follows the edit at once; the first round is excluded. Session start and prompt run the launcher so they can start an absent worker. Codex uses a persistent MCP connection for prompt and tool hooks, avoiding process starts; it has no read hook and starts analyzing new content after the edit.

The four analyzers wired for these largeapp Kotlin files run side by side:

| Analyzer | After a 2 s pause, p50 | Sent back to back, p50 |
|---|---|---|
| Spotless (ktlint) | 15.1 ms | 7.1 ms |
| detekt | 16.4 ms | 7.7 ms |
| detekt with type resolution | 46.4 ms | 29.9 ms |
| Android lint | 62.6 ms | 41.8 ms |

In 226 local agent transcripts the median pause before an edit is 9.6 s, so the 39 ms reply after an edit adds 0.4% to a step. The [performance record](bench/README.md#current-numbers) has the full measurements, including Codex and other file kinds.

The agent receives:

```text
This repository's static analysis reports problems this edit introduced. Fix them now.
<path>
  <line>:<column> <analyzer> <rule>: <message>
```

The task guidance tells the agent to use `bin/entangle check <file>...` for verification and run needed Gradle tasks, such as tests, by name. A shell command asking for repeated analysis still runs unchanged; guidance reports findings or says none were found. A stop can block once with unresolved findings, including ones already delivered. See [limits](docs/operating.md#limits) for coverage and withholding rules.

## Architecture

```mermaid
flowchart TB
    subgraph HARNESS["Agent harnesses"]
        CC["Claude Code<br/>http and command hooks"]
        CX["Codex<br/>mcp_tool and command hooks"]
        CLI["bin/entangle<br/>command hooks, check, status, report"]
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
            SP["Spotless<br/>the build's own steps"]
            BU["buf<br/>the build's own executable,<br/>a process per run"]
            DL["detekt"]
            DT["detekt with type resolution<br/>kept sessions, a lane each"]
            LI["Android lint<br/>kept sessions, a lane each"]
        end
        RC["Repo checks<br/>own pool, a job per check"]
        WS["Workspace<br/>Gradle wiring, worktrees, lint-model classpaths,<br/>sliced baselines, analyzer jars"]
        CACHE[("Results<br/>Caffeine in front of SQLite")]
        LOG[("Event log")]
        METRICS[("Metrics<br/>hourly histograms in SQLite")]
    end

    subgraph REPO["Repository worktrees"]
        GR["Gradle<br/>asked how each project wires the analyzers"]
        SRC["Configs, baselines, version catalog"]
        OUT["Build outputs<br/>lint models, module jars and class directories, rule jars"]
    end

    CC --> HTTP
    CC --> CLI
    CX --> SOCK
    CX --> CLI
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
    POOL --> SP
    POOL --> BU
    POOL --> DL
    POOL --> DT
    POOL --> LI
    SP --> WS
    BU --> WS
    DL --> WS
    DT --> WS
    LI --> WS
    RC --> WS
    WS --> GR
    WS --> SRC
    WS --> OUT
```

## Design principles

- Run the real analyzers with the repository's rules.
- Read file-analysis wiring from the build.
- Share one warm worker per machine.
- Start analysis before the agent needs its answer.
- Report only what the session introduced.
- Advise: tell the agent what the analyzers find and leave its commands as it wrote them.
- Fail open on errors and timeouts.
- Keep analysis state outside target worktrees.

## What it runs

| Worker name | Check | Runs here as | Worktree inputs |
|---|---|---|---|
| `spotless` | Spotless | The steps the build configured, on the build's own Spotless | `.editorconfig` and the rule set jars a step names |
| `buf` | buf | `buf lint`, and `buf format` where the build enforces it, with the build's own executable | buf's settings and the rest of the workspace's protobuf |
| `detekt` | detekt | In-memory syntax analysis | Configs, baseline, custom and compose rules |
| `detekt-tr` | detekt with type resolution | Analysis with kept compiler state | The above and the module classpath |
| `lint` | Android lint | One-file command-line analysis with kept compiler state | Lint configs, baseline, custom checks and model options |
| `repo-check` | The host project's whole-repository checks | The repository's check classes | Built `repo-checks` distribution |

Each file gets the analyzers its build wires for it. Type-aware analysis needs built lint models and compiled outputs in a worktree of the same repository. [Sync](docs/sync.md) describes how wiring is read; [worker](worker/README.md#workspace-workspace) describes build-output reuse.

## Where to read more

- [Operating](docs/operating.md): updating, uninstalling, commands, settings, metrics, stored state and limits.
- [Worker](worker/README.md): packages, scheduling, compiler sessions and classpaths.
- [Detekt bridge](bridge-detekt/README.md): detekt protocol and shared compiler helpers.
- [Lint bridge](bridge-lint/README.md): lint protocol and compiler reuse.
- [Spotless bridge](bridge-spotless/README.md): how the build's steps are run, and the protocol.
- [Sync](docs/sync.md): what is read from Gradle, when, and where it is kept.
- [Performance record](bench/README.md): measurements, profiles and optimization history.
- [Regression tests](regression/README.md): tests that run only locally, against a built worktree of largeapp.
