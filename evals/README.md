# Evals

The evals module runs agent tasks in an external Gradle project with and without entangler. It reports session time, cost, Gradle usage and check results. A project file specifies the checkouts, tasks and grading commands.

Sessions incur model usage costs. The runner stops starting sessions once the recorded cost reaches the project file's `cap` (default 1000 dollars).

## What is compared

| | Without entangler | With entangler |
|---|---|---|
| Prompt | The task and the project's closing text | The same text |
| Harness home | Empty except for the sign-in | The same, plus entangler's hooks |
| Repository | Its own agent instructions and rules | The same |
| How sessions receive static-analysis failures | By running the Gradle task | From entangler, during edits and before each turn ends |

Entangler adds guidance about repeated analyzer tasks; commands run unchanged.

Codex sessions with entangler copy hook trust from the stream's home.

## Setup

1. Install entangler and sync it with the project.
2. Give each stream (one harness and model) its own checkout of the project at the same commit. Build each checkout once to warm Gradle's outputs.
3. Copy [project.example.json](project/project.example.json) and [tasks.example.json](project/tasks.example.json) somewhere outside this repository and fill them in.
4. Run `evals project homes --project <project.json>` to give each stream its own Gradle user home.
5. Check that the unchanged commit passes: `evals project run --project <project.json> --stream <name> --grade-only`, one stream at a time.

Build `evals/build/install/evals/bin/evals` with `./gradlew :evals:installDist`. Use `--help` on a command for its description.

Set each stream's `command` to the harness executable. Do not use a wrapper that sets `CODEX_HOME` or `CLAUDE_CONFIG_DIR`: it would redirect the session to a real harness home. The runner stops if it detects this.

### Project file

| Key | Meaning |
|---|---|
| `base` | The commit every session starts from |
| `tasks` | The tasks file, relative to the project file |
| `var` | Directory for results, transcripts and logs. Default `var` beside the project file |
| `repeats` | Number of runs of the full task list |
| `closing` | Text added to every prompt in both arms |
| `checks` | Names of the Gradle tasks used to grade a change, with `{module}` replaced by each affected module |
| `callers_compile` | The Gradle task that compiles a module that depends on the changed code |
| `streams` | One entry per harness and model: `name`, `harness` (`claude` or `codex`), `model`, `worktree`, and optionally `gradle_home`, `command` (the harness's own executable) and `home` (containing sign-in credentials) |
| `dependency_cache` | The read-only dependency cache the streams' Gradle homes share |
| `main_checkout` | A checkout sessions must not access |
| `session_cap`, `cap`, `timeout` | Claude Code session budget (default $40), recorded-cost cutoff for starting sessions (default $1000), and session timeout in seconds (default 3600) |
| `flags` | Extra patterns, each with a note, for commands the watcher should mark |
| `goal` | Whether Claude Code uses `/goal` to keep sessions running until the work is done. Applies when the whole prompt fits in 8,000 characters. Default `true` |
| `codex_full_access` | Whether a Codex session has full machine access. Default `true`. With `false`, writes are limited to its checkout and build-tool directories under the home directory. Network access remains enabled |
| `withheld_environment` | Environment variable names to withhold from sessions. GitHub tokens are always withheld |

### Tasks

| Key | Meaning |
|---|---|
| `id`, `level`, `kind` | A name, `easy`, `medium` or `heavy`, and a label |
| `prompt` | The task instructions for the session, without Gradle task names |
| `modules` | Modules to check when grading the change |
| `compile` | Modules that depend on the changed code and must still compile |
| `must_match`, `must_not_match` | Path-pattern pairs requiring or forbidding a match in files under the path |
| `must_be_gone` | Paths that must not exist afterwards |
| `tests` | Paths to count tests in before and after the session |

## Running

```sh
evals project steps --project <project.json>
evals project watch --project <project.json> --brief
evals project report --project <project.json>
```

`steps` runs each task without entangler on all streams concurrently, then runs the same task with entangler before moving to the next task. Use `--first` and `--last` to select a range of steps.

Grading starts after the last session ends, and the next step starts after grading ends. Do not run other Gradle commands on the machine during these sessions: the report compares steps by the load their sessions create.

To stop a matrix, run `evals project stop --project <project.json>`. Ending `steps` alone leaves its agent sessions running in the checkouts, where they would overlap the next run's sessions.

Run the evals outside any sandbox. Builds in other checkouts cannot use a Gradle daemon started inside a sandbox and fail within a second.

The runner writes one line per session to `results.jsonl` under the project's `var` directory. It saves each session's transcript and `change.diff` under `runs` in that directory.

## Keeping sessions representative

`watch` lists what each live session is running and marks a command that:

- searches or lists the Gradle user home
- touches a lint or detekt baseline
- changes git state, calls GitHub, or reaches into another checkout
- uses a device or emulator
- sleeps for minutes, kills processes, or switches a check off

A session fails if it adds a baseline entry. Removing entries is allowed.

## What is measured

| Column | Source |
|---|---|
| Runtime | Wall time of the session |
| Cost | Claude Code's reported session cost. For Codex, token counts multiplied by the model's rates in [rates.json](rates.json), in dollars per million tokens for `input`, `cached_input` and `output`. The report omits cost for models without a rate. |
| In Gradle, Gradle runs | Shell commands that run Gradle, and how long they took |
| Static-analysis Gradle runs, time in them | Gradle commands that request a detekt, lint or Spotless task |
| Passes every check | Whether the change meets the task's structural requirements and passes every Gradle task in `checks` |
| Added to a baseline | The change adds a line to a file with `baseline` in its name |
| Each step | Elapsed time for all sessions in the step, summed session time, Gradle time, cost, and the machine's mean load |

## Quality

```sh
evals project quality --project <project.json> --judge <model> --checkout <directory>
```

A Claude Code model grades each session's changes. After grading, `evals project report` includes a quality table at the end. Grading incurs model usage costs, with one judge session per change.

| | |
|---|---|
| Judge input | The task's prompt and the `change.diff` the run saved for the session |
| Read access | The project with the change applied, through `Read`, `Grep` and `Glob` only. It cannot run commands or change files |
| Withheld information | The arm, the model that wrote the change, and the check results |
| Harness home | Empty except for the sign-in |
| System prompt | The [rubric](src/main/resources/com/toasttab/entangler/evals/rubric.txt), the same for every change |

Set `--checkout` to a directory containing the project's files at `base`. A plain copy is sufficient; it need not be a git worktree. Keep it outside other git repositories. The grading command applies each change there with `git apply` for the judge, then removes it afterwards. It reports and skips changes that do not apply. Keep results, transcripts and run directories out of the checkout to avoid revealing the withheld information.

The command runs one judge at a time in each checkout. Repeat `--checkout` for concurrent grading.

The rubric assigns scores from 1 to 5 for five dimensions and an overall score that need not equal their mean.

| Dimension | Question |
|---|---|
| Correctness | Does the changed code do what the task asks, without bugs or lost behavior? |
| Completeness | Is every part of the task done, including callers and wiring? |
| Idiom | Does it read like well-written code in its language, in the style of the code around it? |
| Scope | Is the change limited to what the task needs? Suppressions and baseline additions lower it |
| Tests | Do the tests it adds check the behavior that changed? |

Quality maps the mean dimension score from 1–5 to 0–100. Reports group scores, overall grades and suppression counts by model and arm.

The command writes grades to `quality.jsonl` beside the results, one line per change. You can rerun it: it skips sessions already graded in the current pass. `--pass 2` grades every session a second time. The report then shows the mean absolute difference in quality score over sessions graded twice. The table uses the first pass only.

Limits: judge diffs are truncated at 400,000 characters. Grades are model judgments; repeated passes measure disagreement.
