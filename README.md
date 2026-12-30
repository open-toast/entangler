# entangler

entangler reports static-analysis failures introduced by an AI coding agent's edits as it works. A background process runs the repository's analyzers, and harness hooks ask it about each edit, so the agent gets an answer in milliseconds without running Gradle.

![An entangled pair: a rule over there and an edit right here, joined through entangler](docs/epr.svg)

On a large project with five agent sessions running at once, sessions with entangler finished 11% to 62% faster, cost up to 56% less, and never ended with work that would fail CI's static checks. Without it, one session in three did. See [Impact](#impact).

Status: beta. Works on modern library versions but depends on their internals.

## Install

You need:

- macOS or Linux.
- A JDK (17 or later) to run the Gradle wrapper. The build downloads JDK 27 if it is missing, and the worker runs on that JDK.
- On Linux, a version of `nc` that supports `-U` (OpenBSD netcat or ncat), and a UTF-8 locale for non-ASCII paths.

Clone this repository and install from its root:

```sh
git clone https://github.com/open-toast/entangler.git
cd entangler
bin/entangle install
```

In a source checkout the first run builds entangler. After that it works in every git checkout with a Gradle wrapper at its root. Claude Code needs no additional setup. Codex asks whether to trust the new hooks the next time it opens: choose `Trust all and continue`.

`bin/entangle report` summarizes the reports sent to agents. To uninstall:

```sh
bin/entangle uninstall
bin/entangle stop
```

Logs, caches and settings are outside the installation: see [bin](bin/README.md#state-on-disk) for their locations and what to delete.

## Updating

In a git checkout:

```sh
bin/entangle update
```

If an update changes the hooks, Codex asks you to trust them again.

## Entangler in action

These excerpts are from an agent session in this repository that was splitting the harness code out of the worker. Each shows what a hook told the agent and what the agent did next.

The agent names a file differently from its only class and renames it seven seconds later:

```text
20:36:31  the agent writes Hooks.kt, which holds the class HookHarness
20:36:38  hook
            worker/src/main/kotlin/com/toasttab/entangler/harness/Hooks.kt
              1:0 spotless standard:filename: File 'Hooks.kt' contains a single class, and possibly related top level
                  declarations for that class. The file should be named after the class, 'HookHarness.kt'
20:36:45  mv Hooks.kt HookHarness.kt
```

The agent rewrites a file with a shell script, then formats it with the command the hook gives:

```text
20:38:44  the agent rewrites Install.kt with a script, through the shell
20:38:50  hook
            worker/src/main/kotlin/com/toasttab/entangler/cli/Install.kt
              61:0 spotless format: Spotless's ktlint would rewrite this file, starting at this line, which would read:
                   private val ourUrl =
            A formatter changes more than the line shown. Run this command and do not format by hand.
            To format: entangle format worker/src/main/kotlin/com/toasttab/entangler/cli/Install.kt
20:39:05  entangle format Install.kt
```

## Impact

We ran real agent sessions on six tasks in a large project (about 1,000 modules), with five sessions running at once. We ran each task with and without entangler, using the same prompt and required checks.

| Model | Sessions with / without | Minutes with / without | Cost with / without | Would fail CI's static checks with / without |
|---|---|---|---|---|
| GPT-6.3 Astra | 18 / 18 | 2.0 / 5.3 | $0.77 / $1.25 | 0 / 7 |
| GPT-6.2 Sol | 17 / 18 | 2.7 / 7.2 | $0.40 / $0.92 | 0 / 0 |
| Claude Haiku 5.5 | 16 / 17 | 14.5 / 19.6 | $0.88 / $0.87 | 0 / 13 |
| Claude Opus 5.6 | 17 / 12 | 20.6 / 25.7 | $4.71 / $4.90 | 0 / 3 |
| Claude Fable 5.2 | 15 / 9 | 24.9 / 27.8 | $6.68 / $6.92 | 0 / 1 |

- Faster: 11% to 62% less time per session. Sessions with entangler spent less time in Gradle for every model.
- Cheaper: 38% and 56% less for the two GPT models, and within 4% either way for the Claude models.
- Fewer CI loops: 0 of 83 sessions with entangler ended with a change that fails Spotless, detekt, detekt with type resolution, Android lint or compilation, against 24 of 74 without it.
- Same result: a [blind judge](evals/README.md#quality) scored the final changes as equivalent with and without entangler.

## How it works

At session start, entangler tells the agent that static analysis runs as it works and to skip the Gradle tasks that repeat it (`spotlessCheck`, `detekt`, `lint` and so on), including final checks. `entangle check .` checks all changed files covered by an analyzer in seconds, and [exits non-zero](bin/README.md#what-check-and-format-say-and-how-they-exit) when something is wrong. `entangle format .` formats those files. Hooks then report findings introduced by the session's changes:

```text
This repository's static analysis reports problems your changes introduced. Fix them now.
<path>
  <line>:<column> <analyzer> <rule>: <message>
```

- Baseline findings are subtracted where analysis is reliable; [multi-file and compiler limits](worker/README.md#findings) affect attribution.
- A shell command always runs as the agent wrote it. If the command runs one of those Gradle tasks, the agent also receives analyzer findings for the branch's changed files. This also applies to tasks [behind a variable, in a loop or in a script the command runs](worker/README.md#which-tasks-a-command-asks-for).
- If findings remain when the agent stops, the stop hook keeps the agent from finishing once, and tells it how many files have findings and the command that prints them.
- If the harness identifies individual subagents, a subagent's findings go to that subagent, then to its parent after it stops. Otherwise they go to the session.

## Performance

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

The reply after an edit waits for the slowest analyzer that covers the file. Once a session starts editing a file, each analyzer takes:

| Analyzer | File | Response time (p50 / p90) |
|---|---|---|
| Spotless (ktlint) | Large project (1000 modules), `.kt` | 20.3 / 45.4 ms |
| detekt | Large project (1000 modules), `.kt` | 21.3 / 44.8 ms |
| detekt with type resolution | Large project (1000 modules), `.kt` | 51.3 / 115.6 ms |
| Android lint | Large project (1000 modules), `.kt` | 65.8 / 129.7 ms |
| Spotless (buf format) | Small project, `.proto` | 62.3 / 64.8 ms |
| buf lint | Small project, `.proto` | 71.7 / 75.2 ms |

Measured with Claude Code on an Apple M5 Max with JDK 27. Hook times cover 12 sessions, each editing one Kotlin file in the large project. Events are spaced 2 s apart, because agents pause between edits: across 226 local agent transcripts the median gap before an edit is 9.6 s, so a 94 ms reply adds 1.0%. The other harnesses' numbers and the other file types are in the [performance record](bench/README.md#current-numbers).

## Architecture

Hooks talk to one background process per installation, the worker. Each harness reaches it over loopback HTTP or a Unix socket, as does the command line. A [sync](sync/README.md) queries Gradle to determine which analyzers cover each file. `ServiceLoader` discovers analyzers and harnesses, and the worker loads jars from [`extensions/`](extensions/README.md) alongside the built-in jars. Type-aware analysis uses existing build outputs from this worktree or another worktree of the same repository; see the worker's [classpath limits](worker/README.md#limits).

## Supported analyzers

- [Android lint](analyzer-lint/README.md)
- [detekt](analyzer-detekt/README.md), with and without type resolution
- [Spotless](analyzer-spotless/README.md), running the steps the build configures, such as ktlint and buf format
- [buf lint](analyzer-buf/README.md)

## Supported harnesses

- [Claude Code](harness-claude/README.md)
- [Codex](harness-codex/README.md)
- [Devin](harness-devin/README.md)
- [Antigravity CLI](harness-antigravity/README.md)
- [pi](harness-pi/README.md)
- [OpenCode](harness-opencode/README.md)

## Where to read more

- [bin](bin/README.md): commands, settings and JVM options.
- [worker](worker/README.md): session tracking, scheduling, classpaths, stats and limits.
- [harness-api](harness-api/README.md), [harness-claude](harness-claude/README.md), [harness-codex](harness-codex/README.md), [harness-devin](harness-devin/README.md), [harness-antigravity](harness-antigravity/README.md), [harness-pi](harness-pi/README.md), [harness-opencode](harness-opencode/README.md): the harness contract and its implementations.
- [analyzer-api](analyzer-api/README.md): the analyzer contract, analyzer requests to the worker, and communication between an analyzer's two halves.
- [analyzer-lint](analyzer-lint/README.md), [analyzer-detekt](analyzer-detekt/README.md), [analyzer-spotless](analyzer-spotless/README.md), [analyzer-buf](analyzer-buf/README.md): how each analyzer plans a run and drives its tool. [tool-shared](tool-shared/README.md) contains shared code for the tool halves of detekt and lint.
- [sync](sync/README.md): the information read from Gradle and when sync reads it.
- [gradle-agent](gradle-agent/README.md): a Java agent for the Gradle daemon that makes per-project caching of Tooling API models work, for [syncs through the Tooling API](sync/README.md#through-the-tooling-api).
- [bench](bench/README.md): measurements and profiles.
- [evals](evals/README.md): real agent sessions on tasks in a Gradle project of your own, with and without entangler, graded and priced.
- [regression](regression/README.md): commands that run entangler against a small Android app, and compare its answers with Gradle's.
- [event-log](event-log/README.md): the format of the worker's event log.
- [serialization-marks](buildSrc/README.md#serializable-classes-and-coverage): the annotation on a constructor that a generated serializer does not call.
- [worker-client](worker-client/README.md): worker connections, process execution and file helpers for command modules.
- [buildSrc](buildSrc/README.md): how the build is set up.

## Contributing

See the [contribution guidelines](CONTRIBUTING.md) and the project [code of conduct](CODE-OF-CONDUCT.md).

## License

[Apache License 2.0](LICENSE).
