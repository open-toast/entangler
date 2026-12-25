# entangler

Tells an AI coding agent which static-analysis failures its edit introduces, while it is editing. One warm worker per machine runs the repository's real analyzers without invoking Gradle for each check.

![An entangled pair: a rule over there and an edit right here, joined through entangler](docs/epr.svg)

Status: demo, tried on largeapp.

## Install

Requires macOS and JDK 27. Detekt with type resolution and Android lint also need a built worktree of the repository.

```sh
bin/entangle install
```

The first run builds entangler. From then on it works in every git checkout that has a Gradle wrapper at its root. Claude Code needs no further setup. Codex asks about the new hooks the next time it opens: choose `Trust all and continue`, once in each Codex home you launch it with. Then start sessions as usual. The first file a session changes in a checkout syncs its Gradle builds in the background, which takes a minute or two. `bin/entangle report` shows what sessions were told.

To remove it:

```sh
bin/entangle uninstall
bin/entangle stop
```

## Updating

```sh
bin/entangle update
```

Pulls, rebuilds, restarts the worker and writes the installed hooks again. When an update changes a hook, Codex asks about it the next time it opens: trust it again. The worker compares its build commit with `main` on `origin` at most once an hour.

## Why

Share of static-analysis failures in a large project's pull request builds, by analyzer:

- Find failures while the agent edits, before heavy local validation.
- Cover changed rules through the analyzers' own messages.
- Use the worktree's versions, rules, configuration and accepted findings.
- Work independently of the target repository, with opt-in agent hooks.
- Share analysis across concurrent sessions within bounded memory.
- Record what guidance fires so its usefulness can be evaluated.

## How it works for an agent

Hooks are events sent by the agent runtime. A session works in every checkout it edits a file in or names in a shell command, the main checkout and linked worktrees alike, wherever it was started.

| Step | What the worker does | Wall p50 | p90 |
|---|---|---|---|
| Session start | Records what the repo checks report before the session changes anything, warms the analyzers and tells the agent which Gradle tasks they repeat | 82 ms | 90 ms |
| Prompt | Hands over results that finished after the last reply | 78 ms | 84 ms |
| Read | Starts analyzing the file at low priority, which also builds the module's compiler session | 5 ms | 10 ms |
| Before an edit | Keeps the starting content and starts analyzing it and the content the edit will produce | 5 ms | 8 ms |
| After an edit | Waits for that check, at most 400 ms, and returns the findings the edit introduced | 50 ms | 89 ms |
| Before a shell command | Hands over findings from files an earlier command changed. When the command asks Gradle for tasks the analyzers repeat, tells the agent what they find | not measured | |
| After a shell command | Looks, without holding the reply, for files the command changed or committed in the checkouts it names | not measured | |
| Stop | Looks at every checkout the session worked in, re-analyzes changed files, takes the repo checks' result, blocks once with what is left | 197 ms | 300 ms |

Wall times are with a pause before each event, as an agent has, across 12 sessions checking one file each (`bench/hooks.py`). Session start and prompt run the launcher, which can start a worker that is not running, so their time is process starts; they were measured with a 1.5 s pause and the rest with 2 s.

Analyzers run side by side, so the check takes as long as the slowest. A compiler session keeps a module's compiler state alive between requests.

| Analyzer | After a 2 s pause, p50 | Sent back to back, p50 |
|---|---|---|
| ktlint | 16 ms | 6 ms |
| detekt | 14 ms | 6 ms |
| detekt with type resolution | 41 ms | 17 ms |
| Android lint | 47 ms | 29 ms |
| The check | 50 ms | 29 ms |

The ktlint row is from before ktlint ran as a step of the build's own Spotless. Since then `bin/entangle check` has shown 3 ms a file sent back to back; the figure after a pause was not measured again.

In 226 local agent transcripts the median pause before an edit is 9.6 s, so 50 ms adds 0.5% to a step.

The agent receives:

```text
This repository's static analysis reports problems this edit introduced. Fix them now.
<path>
  <line>:<column> <analyzer> <rule>: <message>
```

Some Gradle tasks repeat the analyzers: in largeapp `spotlessCheck`, `spotlessApply`, `detekt`, `detektTyped`, `lintAll` and their aliases. The agent is told so when its session starts, and that it can leave them out. When a shell command asks Gradle for them anyway, the command runs as written, the analyzers run on the source files the branch changes (what differs from where it left the default branch of `origin`, committed or not), and the agent is told one of:

| The analyzers find | The agent is told |
|---|---|
| Nothing | That the tasks repeated a check that had found no problems, and to leave them out of later commands |
| Problems | The problems, each once |

Hooks only advise: no command is refused or changed, and the person at the keyboard sees none of this. Nothing is said about a task when the branch changes something it reads and its analyzers do not, when the branch changes more than 400 source files (40 for a task that needs the compiler, as `detektTyped` and lint do), or when an analyzer could not check a changed file.

A blocked stop begins: “This repository's static analysis still reports problems your changes introduced. Fix them before finishing.” Findings present in the starting content or already delivered are withheld. Late results arrive with a later tool call, prompt or stop. Lint findings are withheld when typed detekt finds compiler errors in the same content.

## Architecture

```mermaid
flowchart TB
    subgraph HARNESS["Agent harnesses"]
        CC["Claude Code<br/>http hooks"]
        CX["Codex<br/>mcp_tool hooks"]
        CLI["bin/entangle<br/>check, status, report"]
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
- Ask the build how it wires them. Nothing about a repository is hand-written.
- Share one warm worker per machine.
- Start analysis before the agent needs its answer.
- Report only what the session introduced.
- Advise: tell the agent what the analyzers find and leave its commands as it wrote them.
- Fail open on errors and timeouts.
- Write analysis state outside worktrees. Installation adds only local agent configuration, and a sync is an ordinary Gradle run.

## What it runs

| Check | Runs here as | Worktree inputs |
|---|---|---|
| Spotless | The steps the build configured, on the build's own Spotless | `.editorconfig` and the rule set jars a step names |
| buf | `buf lint`, and `buf format` where the build enforces it, with the build's own executable on the workspace the buf plugin sets up | buf's settings and the rest of the workspace's protobuf |
| detekt | In-memory syntax analysis | Configs, baseline, custom and compose rules |
| detekt with type resolution | Analysis with kept compiler state | The above and the module classpath |
| Android lint | One-file command-line analysis with kept compiler state | Lint configs, baseline, custom checks and model options |
| Repo checks | The repository's check classes | Built `repo-checks` distribution |

Which task covers a file, and its configs, baseline, rule jars and versions, come from a [sync](docs/sync.md): one Gradle configuration run per state of a build's logic, shared by every worktree in that state. Configs and baselines are read from the worktree. Missing rule jars and lint models are borrowed from built worktrees of the same repository; models supply classpaths, with other modules represented by current build jars or class directories.

## Where to read more

- [Operating](docs/operating.md): commands, settings, metrics, stored state and limits.
- [Worker](worker/README.md): packages, scheduling, compiler sessions and classpaths.
- [Detekt bridge](bridge-detekt/README.md): detekt protocol and shared compiler helpers.
- [Lint bridge](bridge-lint/README.md): lint protocol and compiler reuse.
- [Spotless bridge](bridge-spotless/README.md): how the build's steps are run, and the protocol.
- [Sync](docs/sync.md): what is read from Gradle, when, and where it is kept.
- [Performance record](bench/README.md): measurements, profiles and optimization history.
- [Regression tests](regression/README.md): tests that run only locally, against a built worktree of largeapp.
