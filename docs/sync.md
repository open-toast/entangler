# Sync

A sync asks Gradle how a checkout's builds wire their static analysis: which task analyzes which files, with which configuration, baseline, rule jars and versions. Nothing about a repository is hand-written.

## What a sync does

1. Runs `./gradlew -p <build> -I sync/model.init.gradle entanglerModel` in the checkout, at low priority and offline first. A run without `--offline` follows a failure.
2. The init script registers one task in every project. The task writes what the configured tasks, extensions and configurations already hold. It resolves and compiles nothing of its own. As with any Gradle command in that checkout, configuration compiles an included build that is out of date.
3. The worker stores the reports as one model in `var/sync/<repository>/<build>/<logic>.json`.

A checkout has one build for each tracked settings script. A nested build with its own wrapper runs on another Gradle and is left alone.

## What the model holds

| Per project | Read from |
|---|---|
| detekt version, plugins and tasks: typed or not, configs, baseline, JVM target, source directories and patterns | Each `dev.detekt.gradle.Detekt` task, the `detekt` extension and the `detektPlugins` configuration |
| Lint: Android Gradle plugin version, config, baseline, custom checks and lint model directories | The Android lint tasks, the `lint` DSL and the `lintChecks` configuration |
| ktlint version, rule jars, targets, and what other Spotless formats read | The Spotless formats and what the build adds to Spotless's configurations |
| Jars built for dependents, and main class directories | The `apiElements` configurations and the `main` source set |
| Tasks that only run analyzers, and umbrella tasks that run them among other work | The declared dependencies of lifecycle tasks |

## Which model a worktree uses

- `<logic>` names the build logic: root build scripts, `gradle.properties`, script plugins under `gradle/`, `buildSrc` and the builds the build includes, as tracked plus uncommitted changes. A worktree with the same build logic uses the same model, whichever worktree it was synced in.
- Settings scripts and version catalogs are left out because they change daily. A new module is synced when a session first changes a file in it. A tool version follows the worktree's catalog: at the sync the worker records which catalog key pinned the version, found through a library of the tool's Maven group.
- Inside a model each project is kept per content of its build script, three at most, and a worktree uses the one that matches its file.
- Without an exact match the newest model or entry answers.

## When a sync runs

| Trigger | Where |
|---|---|
| `bin/entangle sync [<path>]` | That checkout, now, every build |
| A session changes a file, by an edit or through the shell, or `check`, `verify` or `format` is given one, and the file's build logic, its project's build script or its module was not synced as the worktree has it | The file's build in that worktree, in the background, one sync at a time, at most once in 30 minutes per build |

Nothing else starts a sync: not `status`, the start of a session, a shell command or reading a file. A session can look around a checkout, the main one included, without Gradle running there. A failed sync is not retried for an hour, and `var/log/sync.log` has what Gradle printed.

On a large project's root build (about 1,000 projects) a sync takes 20 s with Gradle's configuration cache warm for the worktree and about 100 s the first time. A model is 7 MB, and one unused for 14 days is removed.

## Limits

- A typed detekt task set up exactly as the project's plain task is taken to be the detekt plugin's default for a variant the build does not analyze, when the project sets up other typed tasks differently.
- A detekt plugin, ktlint rule set or lint check named by Maven coordinate is not fetched, except the compose rules. The analyzer is skipped for such a project and says why.
- Lint runs wherever the Android Gradle plugin registers its tasks, whether or not the repository's CI runs them.
- The repo checks are largeapp's and are found by path, not synced.
- A change to build logic made only in a settings script is not noticed until another sync.
