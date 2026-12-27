# Evals in a real project

The [to-do app evals](../README.md) run in a small project where Gradle is quick. These run the same comparison in a large Gradle project as it is: real agent sessions do tasks in the project's own checkouts, with and without entangler's hooks, and each change is graded with the project's own Gradle tasks.

Nothing about the project lives here. A project file outside this repository names its checkouts, tasks and Gradle tasks.

## What is compared

| | Without entangler | With entangler |
|---|---|---|
| Prompt | The task and the project's closing text | The same text |
| Harness home | Empty except for the sign-in | The same, plus entangler's hooks |
| Repository | Its own agent instructions and rules | The same |
| How a session learns of a static-analysis failure | By running the Gradle task | From entangler, as it edits and before its turn ends |

The closing text states the bar, for example that the work must pass detekt with type resolution and lint, so both arms aim at the same outcome. Entangler tells its sessions that the analyzers already run and that the Gradle tasks are not needed. A session that asks for them anyway gets them. The report counts how often that happens.

## Setup

1. Install entangler and sync it with the project.
2. Give each stream (one harness and model) its own checkout of the project at the same commit, built once so Gradle's outputs are warm.
3. Copy [project.example.json](project.example.json) and [tasks.example.json](tasks.example.json) somewhere outside this repository and fill them in.
4. Run `evals project homes --project <project.json>` to give each stream its own Gradle user home.
5. Check that the unchanged commit passes: `evals project run --project <project.json> --stream <name> --grade-only`, one stream at a time.

`evals` is `evals/build/install/evals/bin/evals`, which `./gradlew :evals:installDist` makes. `--help` on a command describes it.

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
| `goal` | Whether Claude Code runs a prompt under `/goal` when the whole prompt fits in 8,000 characters. Default `true` |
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

## Quality

```sh
evals project quality --project <project.json> --judge <model> --checkout <directory>
```

One model grades each session's change as in the [to-do app evals](../README.md#quality): the same rubric, score and second pass, and the report ends with the same table. Grading costs model usage.

The judge is given the task and the saved `change.diff`, and reads the project with the change applied through read-only tools. `--checkout` names a directory that holds the project's files at `base`. A plain copy will do. It need not be a git worktree, and it should not be a directory inside another git repository. The change is applied there with `git apply` for the judge and taken out again afterwards. A change that does not apply is reported and skipped.

Each checkout seats one judge at a time. Give `--checkout` several times to grade side by side.

The judge is never told the arm, the model that wrote the change or what the checks said, so a checkout must hold nothing that reveals them: no results, transcripts or run directories.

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
| Cost, tokens, runtime | As in the to-do app evals |
| In Gradle, Gradle runs | Shell commands that run Gradle, and how long they took |
| Static-analysis Gradle runs, time in them | Those among them that ask for a detekt, lint or Spotless task |
| Passes every check | The change has the form the task asks for and every Gradle task in `checks` passes on it |
| Added to a baseline | The change adds a line to a file with `baseline` in its name |
| Each step | Wall time of the step's sessions together, their summed time and Gradle time, cost, and the machine's mean load |
