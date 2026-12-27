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
| Goal | Claude Code runs the prompt under `/goal` when the whole prompt fits in 8,000 characters, so a session does not stop before the work is done. The `planner` prompt is longer and is given as it is |

A Codex session in the `on` arm copies the trust that the named home already records for entangler's hooks into the session's own home, because Codex runs no hook it was not told to trust.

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

Install entangler first, and set `ANDROID_HOME`. `./gradlew :evals:installDist` makes `evals/build/install/evals/bin/evals`: `evals run --harness claude --model <model>...` runs the sessions and `evals report` prints the tables. `--help` on a command lists its options.

For Codex, give `--command` the harness's own executable. A wrapper that sets `CODEX_HOME` or `CLAUDE_CONFIG_DIR` would put the session back in a real home, and the run stops when it sees that.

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

## Quality

`evals quality --judge <model>` has one Claude Code model grade what each session changed, and `evals report` then ends with a quality table. Grading costs model usage: one judge session per change.

| | |
|---|---|
| What the judge is given | The task's prompt and the diff of the session's workspace against its first commit, with new files |
| What it can read | A copy of the workspace, which holds the change, through `Read`, `Grep` and `Glob` only. It can run and change nothing |
| What it is never told | The arm, the model that wrote the change, and what the checks said. The copy has a name that tells none of them |
| Harness home | Empty except for the sign-in |
| System prompt | The [rubric](src/main/resources/com/toasttab/entangler/evals/rubric.txt), the same for every change |

The rubric scores five dimensions from 1 to 5, and an overall score that need not be their mean.

| Dimension | Question |
|---|---|
| Correctness | Does the changed code do what the task asks, without bugs or lost behavior? |
| Completeness | Is every part of the task done, including callers and wiring? |
| Idiom | Does it read like well-written code in its language, in the style of the code around it? |
| Scope | Is the change limited to what the task needs? Suppressions and baseline additions lower it |
| Tests | Do the tests it adds check the behavior that changed? |

The quality score of a session is the mean of its five dimensions, mapped so that 1 is 0 and 5 is 100. The table has the mean score per model and arm, each dimension's mean, the mean overall score, the sessions graded and the suppressions the judge counted. The two arms of a model are on adjacent lines.

Grades go to `evals/var/quality.jsonl`, one line a change. A session already graded in a pass is skipped, so the command can be repeated. `--pass 2` grades every session a second time, and the report then says how far the two passes are apart: the mean absolute difference in the quality score over the sessions graded twice. The table itself uses the first pass only.

Limits: a diff longer than 400,000 characters is cut for the judge, and the grade is one model's opinion, so read differences between arms against the judge's disagreement with itself.
