# Evals

Real agent sessions do tasks in a Gradle project of your own, as it is, once with entangler's hooks and once without. Each change is graded with the project's own Gradle tasks and each session is priced. The question is what entangler changes: runtime, cost, how often the agent runs Gradle, and whether it leaves the checks passing.

Nothing about the project lives here. A project file outside this repository names its checkouts, tasks and Gradle tasks.

Sessions cost model usage. No session starts once the dollars in the project file's `cap` (default 1000) are recorded in the results.

## What is compared

| | Without entangler | With entangler |
|---|---|---|
| Prompt | The task and the project's closing text | The same text |
| Harness home | Empty except for the sign-in | The same, plus entangler's hooks |
| Repository | Its own agent instructions and rules | The same |
| How a session learns of a static-analysis failure | By running the Gradle task | From entangler, as it edits and before its turn ends |

The closing text states the bar, for example that the work must pass detekt with type resolution and lint, so both arms aim at the same outcome. Entangler tells its sessions that the analyzers already run and that the Gradle tasks are not needed. A session that asks for them anyway gets them. The report counts how often that happens.

A Codex session with entangler copies the trust that the stream's home already records for entangler's hooks into the session's own home, because Codex runs no hook it was not told to trust.

## Setup

1. Install entangler and sync it with the project.
2. Give each stream (one harness and model) its own checkout of the project at the same commit, built once so Gradle's outputs are warm.
3. Copy [project.example.json](project/project.example.json) and [tasks.example.json](project/tasks.example.json) somewhere outside this repository and fill them in.
4. Run `evals project homes --project <project.json>` to give each stream its own Gradle user home.
5. Check that the unchanged commit passes: `evals project run --project <project.json> --stream <name> --grade-only`, one stream at a time.

`evals` is `evals/build/install/evals/bin/evals`, which `./gradlew :evals:installDist` makes. `--help` on a command describes it.

For a stream's `command`, name the harness's own executable. A wrapper that sets `CODEX_HOME` or `CLAUDE_CONFIG_DIR` would put the session back in a real home, and the run stops when it sees that.

### Project file

| Key | Meaning |
|---|---|
| `base` | The commit every session starts from |
| `tasks` | The tasks file, relative to the project file |
| `var` | Where results, transcripts and logs go. Default `var` beside the project file |
| `repeats` | How many times the whole task list is run |
| `closing` | Text added to every prompt in both arms |
| `checks` | The Gradle tasks that grade a change, by name, with `{module}` for each module the task changes |
| `callers_compile` | The Gradle task that compiles a module that uses what the task changes |
| `streams` | One entry per harness and model: `name`, `harness` (`claude` or `codex`), `model`, `worktree`, and optionally `gradle_home`, `command` (the harness's own executable) and `home` (where the sign-in is) |
| `dependency_cache` | The read-only dependency cache the streams' Gradle homes share |
| `main_checkout` | A checkout sessions must stay out of |
| `session_cap`, `cap`, `timeout` | Dollars one Claude Code session may spend, dollars after which no session starts, and seconds before a session is ended |
| `flags` | Extra patterns, each with a note, for commands the watcher should mark |
| `goal` | Whether Claude Code runs a prompt under `/goal` when the whole prompt fits in 8,000 characters, so a session does not stop before the work is done. Default `true` |
| `codex_full_access` | Whether a Codex session has the whole machine. Default `true`. With `false` it may write only its checkout and the build tools' directories under the home, with the network |
| `withheld_environment` | Names of environment variables that no session is given, besides the GitHub tokens, which are always withheld |

### Tasks

| Key | Meaning |
|---|---|
| `id`, `level`, `kind` | A name, `easy`, `medium` or `heavy`, and a label |
| `prompt` | What the session is asked to do. It names no Gradle task |
| `modules` | The modules whose checks grade the change |
| `compile` | Modules that use what changes and must still compile |
| `must_match`, `must_not_match` | Pairs of a path and a pattern that some file under the path must or must not match |
| `must_be_gone` | Paths that must not exist afterwards |
| `tests` | Paths whose test count is recorded before and after |

## Running

```sh
evals project steps --project <project.json>
evals project watch --project <project.json> --brief
evals project report --project <project.json>
```

`steps` goes breadth first: a task without entangler on every stream at once, then the same task with it, then the next task. `--first` and `--last` pick a range of steps.

A step's sessions run side by side. Grading starts when the last of them has ended, and the next step when grading has. Nothing else should use Gradle on the machine while a step's sessions run: the report compares steps by the load their own sessions make.

To stop a matrix, run `evals project stop --project <project.json>`. Ending `steps` alone leaves its agent sessions running in the checkouts, where they would overlap the next run's sessions.

Run it outside any sandbox. A Gradle daemon started inside one cannot be used by another checkout's build, which then fails within a second.

Results go to `results.jsonl` under the project's `var`, one line a session, and each session's transcript and `change.diff` stay under `runs` there.

## Keeping sessions representative

`watch` lists what each live session is running and marks a command that:

- searches or lists the Gradle user home
- touches a lint or detekt baseline
- changes git state, calls GitHub, or reaches into another checkout
- uses a device or emulator
- sleeps for minutes, kills processes, or switches a check off

When a session does something a developer's agent would not be left to do, add a sentence to `closing` that rules it out, for both arms, set aside the affected steps and run them again. A session that adds an entry to a baseline is counted as not passing. Removing an entry that no longer applies is fine.

## What is measured

| Column | Source |
|---|---|
| Runtime | Wall time of the session |
| Cost | What Claude Code reports for the session. For Codex, its token counts at the rates in [rates.json](rates.json), dollars per million tokens by model for `input`, `cached_input` and `output`; with no rate for a model the cost is left out. The rates there are standard-tier list prices from OpenAI's pricing page and, for older models, from price trackers, as of December 2026 |
| In Gradle, Gradle runs | Shell commands that run Gradle, and how long they took |
| Static-analysis Gradle runs, time in them | Those among them that ask for a detekt, lint or Spotless task |
| Passes every check | The change has the form the task asks for and every Gradle task in `checks` passes on it |
| Added to a baseline | The change adds a line to a file with `baseline` in its name |
| Each step | Wall time of the step's sessions together, their summed time and Gradle time, cost, and the machine's mean load |

## Quality

```sh
evals project quality --project <project.json> --judge <model> --checkout <directory>
```

One Claude Code model grades what each session changed, and `evals project report` then ends with a quality table. Grading costs model usage: one judge session per change.

| | |
|---|---|
| What the judge is given | The task's prompt and the `change.diff` the run saved for the session |
| What it can read | The project with the change applied, through `Read`, `Grep` and `Glob` only. It can run and change nothing |
| What it is never told | The arm, the model that wrote the change, and what the checks said |
| Harness home | Empty except for the sign-in |
| System prompt | The [rubric](src/main/resources/com/toasttab/entangler/evals/rubric.txt), the same for every change |

`--checkout` names a directory that holds the project's files at `base`. A plain copy will do. It need not be a git worktree, and it should not be a directory inside another git repository. The change is applied there with `git apply` for the judge and taken out again afterwards. A change that does not apply is reported and skipped. A checkout must hold nothing that reveals what the judge is never told: no results, transcripts or run directories.

Each checkout seats one judge at a time. Give `--checkout` several times to grade side by side.

The rubric scores five dimensions from 1 to 5, and an overall score that need not be their mean.

| Dimension | Question |
|---|---|
| Correctness | Does the changed code do what the task asks, without bugs or lost behavior? |
| Completeness | Is every part of the task done, including callers and wiring? |
| Idiom | Does it read like well-written code in its language, in the style of the code around it? |
| Scope | Is the change limited to what the task needs? Suppressions and baseline additions lower it |
| Tests | Do the tests it adds check the behavior that changed? |

The quality score of a session is the mean of its five dimensions, mapped so that 1 is 0 and 5 is 100. The table has the mean score per model and arm, each dimension's mean, the mean overall score, the sessions graded and the suppressions the judge counted. The two arms of a model are on adjacent lines.

Grades go to `quality.jsonl` beside the results, one line a change. A session already graded in a pass is skipped, so the command can be repeated. `--pass 2` grades every session a second time, and the report then says how far the two passes are apart: the mean absolute difference in the quality score over the sessions graded twice. The table itself uses the first pass only.

Limits: a diff longer than 400,000 characters is cut for the judge, and the grade is one model's opinion, so read differences between arms against the judge's disagreement with itself.
