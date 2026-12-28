# entangler

Tells an AI coding agent which static-analysis failures its edit introduces while it is editing. A background process runs the repository's analyzers, and harness hooks ask it about each edit, so the agent gets an answer in milliseconds without running Gradle.

![An entangled pair: a rule over there and an edit right here, joined through entangler](docs/epr.svg)

Status: beta. Works on modern library versions but depends on their internals.

## Install

Requires macOS or Linux, and JDK 27. On Linux, JDK 27 must be `java` on the path, `nc` must be a netcat with `-U` (OpenBSD netcat or ncat), and a UTF-8 locale is needed for paths that are not ASCII.

```sh
bin/entangle install
```

In a source checkout the first run builds entangler. After that it works in every git checkout with a Gradle wrapper at its root. Claude Code needs no additional setup. Codex asks whether to trust the new hooks the next time it opens: choose `Trust all and continue`.

`bin/entangle report` shows what agents have been told. To uninstall:

```sh
bin/entangle uninstall
bin/entangle stop
```

Logs, caches and settings are outside the installation: [bin](bin/README.md#state-on-disk) says where, and what to delete.

## Updating

In a git checkout:

```sh
bin/entangle update
```

If an update changes the hooks, Codex asks you to trust them again.

## Entangler in action

A Claude Code session was at work in this repository, splitting the harness code out of the worker. Each excerpt shows what a hook told the agent and what the agent did next.

A file named for something other than its one class, renamed seven seconds later:

```text
20:36:31  the agent writes Hooks.kt, which holds the class HookHarness
20:36:38  hook
            worker/src/main/kotlin/com/toasttab/entangler/harness/Hooks.kt
              1:0 spotless standard:filename: File 'Hooks.kt' contains a single class, and possibly related top level
                  declarations for that class. The file should be named after the class, 'HookHarness.kt'
20:36:45  mv Hooks.kt HookHarness.kt
```

A file a shell script rewrote, formatted with the command the hook named:

```text
20:38:44  the agent rewrites Install.kt with a script, through the shell
20:38:50  hook
            worker/src/main/kotlin/com/toasttab/entangler/cli/Install.kt
              61:0 spotless format: Spotless's ktlint would rewrite this file, starting at this line, which would read:
                   private val ourUrl =
            To format: entangle format worker/src/main/kotlin/com/toasttab/entangler/cli/Install.kt
20:39:05  entangle format Install.kt
```

## Why

Static-analysis failures are a common reason a pull request's build fails. Catching one before the PR build means running Gradle tasks that take minutes. Entangler runs the same analyzers on each file as the agent edits it, with that checkout's rules, configuration and baselines.

## How it works

When a session starts, the agent is told that static analysis runs as it works, and not to run the Gradle tasks that repeat it (`spotlessCheck`, `detekt`, `lint` and so on). Later replies report findings introduced by the session's changes:

```text
This repository's static analysis reports problems your changes introduced. Fix them now.
<path>
  <line>:<column> <analyzer> <rule>: <message>
```

- Baseline findings are subtracted where analysis is reliable; [multi-file and compiler limits](worker/README.md#findings) affect attribution.
- A shell command always runs as the agent wrote it. If it asks Gradle for one of those tasks, the agent also gets a note with what the analyzers found in the files the branch changes.
- If findings remain when the agent stops, the stop hook holds the turn once with one line: how many files have findings and the command that prints them.
- Claude Code routes a subagent's findings to that subagent, then to the parent after it stops. Codex attributes files to the session.

## Performance

What each hook does in Claude Code, and how long the agent waits for it:

| Hook | What entangler does | Response time (p50 / p90) |
|---|---|---|
| Session start | Tells the agent which Gradle tasks to skip | 83.1 / 101.2 ms |
| Prompt | Passes on findings that arrived after the last tool call | 70.4 / 84.7 ms |
| Read | Starts analyzing the file, in case an edit follows | 6.2 / 9.9 ms |
| Before an edit | Starts analyzing the new content | 6.4 / 8.8 ms |
| After an edit | Replies with the findings the edit introduced | 93.5 / 201.6 ms |
| Before a shell command | Passes on findings in files that earlier commands changed | 3.3 / 4.0 ms |
| After a shell command | Starts looking for files the command changed | 2.8 / 3.6 ms |
| Before a shell command that runs those Gradle tasks | Adds the note about the branch's findings | 241.1 / 249.0 ms |
| Stop | Rechecks the files the session changed, and holds the turn once if findings remain | 6.4 / 7.9 ms |
| After any other tool call | Notes that a file may have changed unseen | 3.2 / 3.6 ms |
| Stop after such a call | Looks through the checkout for changed files first | 195.2 / 204.0 ms |

The reply after an edit waits for the slowest analyzer that covers the file. On a file a session has begun to edit, each takes:

| Analyzer | File | Response time (p50 / p90) |
|---|---|---|
| Spotless (ktlint) | Large project (1000 modules), `.kt` | 20.3 / 45.4 ms |
| detekt | Large project (1000 modules), `.kt` | 21.3 / 44.8 ms |
| detekt with type resolution | Large project (1000 modules), `.kt` | 51.3 / 115.6 ms |
| Android lint | Large project (1000 modules), `.kt` | 65.8 / 129.7 ms |
| Spotless (buf format) | Small project, `.proto` | 62.3 / 64.8 ms |
| buf lint | Small project, `.proto` | 71.7 / 75.2 ms |

Measured on an Apple M5 Max with JDK 27. Hook times cover 12 sessions, each editing one Kotlin file in the large project. Events are spaced 2 s apart, because agents pause between edits: across 226 local agent transcripts the median gap before an edit is 9.6 s, so a 94 ms reply adds 1.0%. Codex's numbers and the other file types are in the [performance record](bench/README.md#current-numbers).

## Architecture

Hooks reach one background process per installation, the worker: Claude Code over loopback HTTP, Codex and the command line over a Unix socket.

```mermaid
flowchart TB
    subgraph HARNESS["Agent harnesses"]
        CX["Codex"]
        CC["Claude Code"]
    end

    subgraph BIN["bin"]
        MCP["entangle-mcp<br/>Codex's MCP connection"]
        CLI["entangle<br/>commands and command hooks,<br/>starts the worker"]
    end

    subgraph WORKER["Worker: one JVM per installation"]
        SOCK["Unix socket"]
        HTTP["Loopback HTTP"]
        GUIDE["Guidance<br/>per session: each file before its first change,<br/>what has been reported, what to say now"]
        SCHED["Scheduler<br/>results kept in memory, identical requests share one run,<br/>a virtual thread per run"]
        HOST["Analyzer host<br/>what an analyzer may ask of the worker:<br/>files, the synced build, class loaders, scratch trees"]
        WS["Workspace<br/>synced models, classpaths,<br/>per-file baseline slices, analyzer jars"]
    end

    subgraph ANALYZERS["Analyzer modules, found on the worker's class path"]
        subgraph PLAN["Planning halves, in the worker's class loader"]
            LI["analyzer-lint"]
            DT["analyzer-detekt<br/>with type resolution and without"]
            SP["analyzer-spotless"]
            BU["analyzer-buf<br/>the build's executable,<br/>one process per run"]
        end
        subgraph TOOLS["Tool halves, each in a class loader over the tool's own jars"]
            LT["lint<br/>cached compiler sessions,<br/>one run in each at a time"]
            DTT["detekt<br/>syntax only: concurrent requests<br/>type resolution: cached compiler sessions,<br/>one run in each at a time"]
            ST["Spotless<br/>the build's own steps and libraries"]
        end
    end

    subgraph REPO["A checkout and its repository's other worktrees"]
        GR["Gradle with the sync plugin<br/>says which analyzers cover which files"]
        SRC["Sources, configs, baselines, version catalog"]
        OUT["Build outputs<br/>lint models, module jars and classes, rule jars"]
    end

    CX -- "other hooks" --> MCP
    CX -- "session start" --> CLI
    CC -- "session start, prompt" --> CLI
    CC -- "tool and stop hooks" --> HTTP
    MCP --> SOCK
    CLI --> SOCK
    SOCK --> GUIDE
    HTTP --> GUIDE
    GUIDE --> SCHED
    SCHED --> LI
    SCHED --> DT
    SCHED --> SP
    SCHED --> BU
    LI --> LT
    DT --> DTT
    SP --> ST
    LI --> HOST
    DT --> HOST
    SP --> HOST
    BU --> HOST
    HOST --> WS
    WS -- "sync" --> GR
    WS --> SRC
    WS --> OUT
```

## What it runs

| Check | How it runs here | What it reads from the checkout |
|---|---|---|
| Spotless | The steps the build configured (ktlint, buf format and so on), on the build's own Spotless | Every `.editorconfig` from the file's directory up, and any settings file or rule set jar a step names |
| buf | `buf lint`, and `buf format` where the build enforces it, with the build's buf executable | buf's configuration and the rest of the workspace's protobuf |
| detekt | In memory, syntax only | Configs, baseline, custom and Compose rules |
| detekt with type resolution | In memory, on a cached compiler session | The same, and the module's classpath |
| Android lint | Lint's command-line flow for one file, or for a resource file with its module's other XML resources, on a cached compiler session | Lint config, baseline, custom checks and lint models |

A [sync](sync/README.md) asks Gradle which analyzers cover which files. Type-aware analysis uses existing build outputs from this worktree or another worktree of the same repository; see the worker's [classpath limits](worker/README.md#limits).

## Where to read more

- [bin](bin/README.md): commands, settings and JVM options.
- [worker](worker/README.md): session tracking, scheduling, classpaths, stats and limits.
- [harness-api](harness-api/README.md), [harness-claude](harness-claude/README.md), [harness-codex](harness-codex/README.md): the harness contract and its implementations.
- [analyzer-api](analyzer-api/README.md): the analyzer contract, what an analyzer asks of the worker, and how the two halves of an analyzer talk.
- [analyzer-lint](analyzer-lint/README.md), [analyzer-detekt](analyzer-detekt/README.md), [analyzer-spotless](analyzer-spotless/README.md), [analyzer-buf](analyzer-buf/README.md): how each analyzer plans a run and drives its tool. [tool-shared](tool-shared/README.md) is what the tool halves of detekt and lint share.
- [sync](sync/README.md): what is read from Gradle, and when.
- [bench](bench/README.md): measurements and profiles.
- [evals](evals/README.md): real agent sessions on tasks in a Gradle project of your own, with and without entangler, graded and priced.
- [regression](regression/README.md): commands that run entangler against a small Android app, and compare its answers with Gradle's.
- [worker-client](worker-client/README.md): worker connections, process execution and file helpers for command modules.
- [buildSrc](buildSrc/README.md): how the build is set up.
