# Evals

Real agent sessions do coding tasks on the [to-do app](../regression/todo), once with entangler's hooks and once without, and each session is graded and priced. The question is what entangler changes: runtime, cost, how often the agent runs Gradle, and whether it leaves the build passing.

For the same comparison in a large project of your own, see [project](project/README.md).

Sessions cost model usage. `run` stops before a session once `--cap` dollars (default 1000) are recorded in the results file.

## What a session gets

| | |
|---|---|
| Workspace | A fresh copy of the to-do app as its own git repository, already built |
| Harness home | Empty except for the sign-in: no agent instructions, memories, skills or settings |
| Entangler | Its hooks in the `on` arm, nothing in the `off` arm |
| Prompt | The task, then "Write unit tests for what you add. The work is done when `./gradlew check` passes." It names no analyzer and is the same in both arms |
| Goal | Claude Code runs the prompt under `/goal`, so a session does not stop before the work is done |

## Tasks

[tasks.json](tasks.json) holds the prompts. Each has an acceptance test in [acceptance](acceptance) that the agent never sees.

| Task | Level | What is asked for |
|---|---|---|
| `rename` | Easy | Rename a task, refusing a blank title or an unknown id |
| `undo` | Easy | Undo and redo with exact restoration and a 50-step limit |
| `quickadd` | Medium | Priorities, due dates, repeating tasks and tags, with a one-line syntax that sets them, a sort order over all of it, and tag filters in the app |
| `sync` | Medium | Two copies of a list that record their changes and merge to the same result in any order, with a rule for each kind of conflict |
| `planner` | Heavy | `quickadd` and `sync` together with renaming, filtering, saving across restarts, undo, several named lists, search and due dates: nine parts, each with its own acceptance test |
| `replicas` | Heavy | `sync` together with priorities, due dates, renaming, filtering, saving across restarts, undo, several named lists and search: nine parts, each with its own acceptance test |

The levels are sized by cost. On the largest models a session without entangler costs under $1 for an easy task, $1 to $2 for a medium one and $5 to $10 for a heavy one.

## Running

Install entangler first, and set `ANDROID_HOME`. The `evals` module is the program. Install it once and run it from anywhere in the checkout, on JDK 21 or later:

```sh
./gradlew :evals:installDist
evals/build/install/evals/bin/evals run --harness claude --model <model>...
evals/build/install/evals/bin/evals run --harness codex --model <model>... --command <codex's own executable>
evals/build/install/evals/bin/evals report
```

Or run a command through Gradle: `./gradlew -q :evals:run --args="report"`. `--help` on a command describes it.

`report` takes another results file as its argument.

| Option | Meaning |
|---|---|
| `--tasks rename,sync` | Only these tasks |
| `--levels heavy` | Only tasks of these levels |
| `--arms on,off` | Which arms to run |
| `--repeats 3` | Sessions per task, model and arm |
| `--home <directory>` | The harness home to take the sign-in from, and for the `on` arm entangler's hooks. Default `~/.claude` or `~/.codex` |
| `--command <executable>` | The harness's own executable. A wrapper that sets `CODEX_HOME` or `CLAUDE_CONFIG_DIR` would put the session back in a real home, and the run stops when it sees that |
| `--timeout 2700` | Seconds before a session is ended |
| `--session-cap 15` | Dollars one Claude Code session may spend |
| `--no-goal` | Give Claude Code the prompt as it is, not under `/goal` |

Results go to `evals/var/results.jsonl`, one line a session, and each session's transcript and workspace stay under `evals/var/runs`.

## What is measured

| Column | Source |
|---|---|
| Runtime | Wall time of the session |
| Cost | What Claude Code reports for the session. For Codex, its token counts at the rates in [rates.json](rates.json), dollars per million tokens by model for `input`, `cached_input` and `output`; with no rate for a model the cost is left out. The rates there now are standard-tier list prices from OpenAI's pricing page and, for older models, from price trackers, as of December 2026 |
| Gradle runs, In Gradle | Shell commands that ran `gradlew`, and how long they ran |
| `check` passes | `./gradlew check` on the workspace after the session |
| Hidden test passes | The task's acceptance test against what the agent wrote |
| Tests added | `@Test` functions the session added |

## Sources

| File | What it holds |
|---|---|
| `Run.kt`, `Report.kt` | The two commands, the template and the grading of a session's copy |
| `Sessions.kt`, `Usage.kt` | A session's home and command line, and its tokens, cost and shell commands from what the harness printed |
| `Machine.kt` | The clock, the load and every process the commands start, which tests replace |
| `Rows.kt`, `Format.kt`, `Places.kt` | Results files, number formats and tables, and where the checkout's files are |
| `Machine.kt` aside, the process runner, the worker's event log and the tree copy | In the [worker-client](../worker-client/README.md) module |
| `Project*.kt`, `Homes.kt`, `Steps.kt`, `Stop.kt`, `Watch.kt`, `Listing.kt` | The [project](project/README.md) commands |

A Codex session in the `on` arm copies the trust that the named home already records for entangler's hooks into the session's own home, because Codex runs no hook it was not told to trust.
