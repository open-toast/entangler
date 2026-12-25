# entangler

Tells an AI coding agent which static-analysis failures its edit introduces, while it is editing. A background process runs the repository's own analyzers, and Claude Code and Codex hooks ask it about each edit, so the agent gets an answer in milliseconds without running Gradle.

![An entangled pair: a rule over there and an edit right here, joined through entangler](docs/epr.svg)

Status: demo. Tried on largeapp and on this repository.

## Install

Requires macOS and JDK 27.

```sh
bin/entangle install
```

The first run builds entangler. After that it works in every git checkout with a Gradle wrapper at its root. Claude Code needs no additional setup. Codex asks whether to trust the new hooks the next time it opens: choose `Trust all and continue`.

`bin/entangle report` shows what agents have been told. To uninstall:

```sh
bin/entangle uninstall
bin/entangle stop
```

## Updating

```sh
bin/entangle update
```

If an update changes the hooks, Codex asks you to trust them again.

## Why

In the 30 days to 2026-12-24, largeapp's PR builds reported several thousand code-quality rule failures across more than a hundred rules: Android lint about half, the two detekt modes most of the rest, repo checks a few percent. Catching one before the PR build means running Gradle tasks that take minutes. Entangler runs the same analyzers on each file as the agent edits it, with that checkout's rules, configuration and baselines.

## How it works

When a session starts, the agent is told that static analysis runs as it works, and not to run the Gradle tasks that repeat it (`spotlessCheck`, `detekt`, `lint` and so on). After that entangler speaks only when an edit introduces a finding:

```text
This repository's static analysis reports problems this edit introduced. Fix them now.
<path>
  <line>:<column> <analyzer> <rule>: <message>
```

- Findings the file already had are not reported.
- A shell command always runs as the agent wrote it. If it asks Gradle for one of those tasks, the agent also gets a note with what the analyzers found in the files the branch changes.
- If findings remain when the agent stops, the stop hook holds the turn once and lists them.

What each hook does in Claude Code, and how long the agent waits for it:

| Hook | What entangler does | Response time (p50 / p90) |
|---|---|---|
| Session start | Tells the agent which Gradle tasks to skip and starts the baseline repo checks | 99.9 / 110.3 ms |
| Prompt | Passes on findings that arrived after the last tool call | 75.5 / 78.8 ms |
| Read | Starts analyzing the file, in case an edit follows | 7.1 / 8.3 ms |
| Before an edit | Starts analyzing the new content | 6.8 / 8.8 ms |
| After an edit | Replies with the findings the edit introduced | 38.6 / 92.6 ms |
| Before a shell command | Passes on findings in files that earlier commands changed | 3.4 / 3.6 ms |
| After a shell command | Starts looking for files the command changed | 3.0 / 3.5 ms |
| Before a shell command that runs those Gradle tasks | Adds the note about the branch's findings | 243.0 / 247.0 ms |
| Stop after a change | Rechecks the changed files and runs the repo checks | 805.5 / 854.1 ms |
| Stop with nothing changed since the last one | Reuses the repo-check results | 212.0 / 214.0 ms |

Analysis starts before the edit is written, so the reply after an edit waits less than a whole check takes:

| Analyzer | File | Response time (p50 / p90) |
|---|---|---|
| Spotless (ktlint) | largeapp `.kt` | 15.1 / 37.8 ms |
| detekt | largeapp `.kt` | 16.4 / 37.3 ms |
| detekt with type resolution | largeapp `.kt` | 46.4 / 161.8 ms |
| Android lint | largeapp `.kt` | 62.6 / 200.2 ms |
| Spotless (buf format) | entangler `.proto` | 51.8 / 54.5 ms |
| buf lint | entangler `.proto` | 60.5 / 62.4 ms |

largeapp's repo checks take about 0.6 s together. They run in the background when a session first touches a checkout, and again at a stop.

Measured 2026-12-25 on an Apple M5 Max with JDK 27. The hook times are from 12 sessions that each edit one Kotlin file in largeapp. Events are spaced 2 s apart, because agents pause between edits: across 226 local agent transcripts the median gap before an edit is 9.6 s, so a 39 ms reply adds 0.4%. Codex's numbers and the other file types are in the [performance record](bench/README.md#current-numbers).

## Architecture

Hooks reach one background process per machine, the worker: Claude Code over loopback HTTP, Codex and the command line over a Unix socket.

```mermaid
flowchart TB
    subgraph HARNESS["Agent harnesses"]
        CC["Claude Code"]
        CX["Codex"]
    end

    subgraph BIN["bin"]
        CLI["entangle<br/>commands and command hooks,<br/>starts the worker"]
        MCP["entangle-mcp<br/>Codex's MCP connection"]
    end

    subgraph WORKER["Worker: one JVM per machine"]
        HTTP["Loopback HTTP"]
        SOCK["Unix socket"]
        GUIDE["Guidance<br/>per session: each file as first seen,<br/>what has been reported, what to say now"]
        SCHED["Scheduler<br/>cached results, identical requests share one run"]
        POOL["Pool<br/>urgent jobs first,<br/>one job at a time per compiler session"]
        subgraph ANALYZERS["Analyzers: the tools' own code, kept apart from the worker's"]
            SP["Spotless bridge<br/>the build's own steps and libraries"]
            DT["detekt bridge<br/>syntax only, and with type resolution<br/>on cached compiler sessions"]
            LI["lint bridge<br/>cached compiler sessions"]
            BU["buf<br/>the build's executable,<br/>one process per run"]
        end
        RC["Repo checks<br/>largeapp only"]
        WS["Workspace<br/>synced models, classpaths,<br/>per-file baseline slices, analyzer jars"]
        CACHE[("Results<br/>Caffeine in front of SQLite")]
        LOG[("Event log and metrics")]
    end

    subgraph REPO["A checkout and its repository's other worktrees"]
        GR["Gradle with the sync plugin<br/>says which analyzers cover which files"]
        SRC["Sources, configs, baselines, version catalog"]
        OUT["Build outputs<br/>lint models, module jars and classes, rule jars"]
    end

    CC -- "tool and stop hooks" --> HTTP
    CC -- "session start, prompt" --> CLI
    CX -- "session start" --> CLI
    CX -- "other hooks" --> MCP
    CLI --> SOCK
    MCP --> SOCK
    HTTP --> GUIDE
    SOCK --> GUIDE
    GUIDE --> SCHED
    GUIDE --> RC
    GUIDE --> LOG
    SCHED --> LOG
    SCHED --> CACHE
    SCHED --> POOL
    POOL --> SP
    POOL --> DT
    POOL --> LI
    POOL --> BU
    SP --> WS
    DT --> WS
    LI --> WS
    BU --> WS
    RC --> WS
    WS -- "sync" --> GR
    WS --> SRC
    WS --> OUT
```

## Design principles

- Run the real analyzers, with the rules, configuration and baselines of the checkout being edited.
- Learn from the Gradle build which analyzers cover a file, not from a second configuration.
- One background process per machine, shared by every session and checkout.
- Start analyzing before the answer is needed.
- Report only what the session introduced.
- Advise: commands run as the agent wrote them.
- Fail open: after an error or a timeout the agent hears nothing.
- Keep entangler's state out of the repositories it checks.

## What it runs

| Check | How it runs here | What it reads from the checkout |
|---|---|---|
| Spotless | The steps the build configured (ktlint, buf format and so on), on the build's own Spotless | `.editorconfig` and any rule set jars a step names |
| buf | `buf lint`, and `buf format` where the build enforces it, with the build's buf executable | buf's configuration and the rest of the workspace's protobuf |
| detekt | In memory, syntax only | Configs, baseline, custom and Compose rules |
| detekt with type resolution | In memory, on a cached compiler session | The same, and the module's classpath |
| Android lint | Lint's command-line flow for one file, on a cached compiler session | Lint config, baseline, custom checks and lint models |
| Repo checks | largeapp only: the whole-repository checks its PR build runs, loaded from the built `repo-checks` distribution | The whole checkout |

A [sync](sync/README.md) asks Gradle once per build which of these cover which files. The two type-aware analyzers need a built checkout: lint models and compiled classes, from this worktree or another worktree of the same repository.

## Where to read more

Each directory documents its own code.

- [bin](bin/README.md): commands, settings and JVM options.
- [worker](worker/README.md): how the worker is put together, what it stores, its metrics and its limits.
- [sync](sync/README.md): what is read from Gradle, and when.
- [bridge-detekt](bridge-detekt/README.md), [bridge-lint](bridge-lint/README.md), [bridge-spotless](bridge-spotless/README.md): how each analyzer is driven. [bridge-protocol](bridge-protocol/README.md) is what they share with the worker, [bridge-shared](bridge-shared/README.md) what detekt and lint share with each other.
- [bench](bench/README.md): measurements, profiles and everything tried to make it faster.
- [regression](regression/README.md): tests that need a built worktree of a large Android project.
- [buildSrc](buildSrc/README.md): how the build is set up.
