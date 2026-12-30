# Contributing

Before contributing, discuss the change you wish to make with the repository owners through an issue or another channel.

Follow the [code of conduct](CODE-OF-CONDUCT.md) in all project interactions. See GitHub's [pull request guide](https://help.github.com/en/github/collaborating-with-issues-and-pull-requests/creating-a-pull-request-from-a-fork) for the submission process.

## Accurate, or explicitly unknown

entangler tells an agent what the build's own analyzer task would report on a file. Return that result, or state plainly that it cannot be known here and name the Gradle task that settles it.

- Never guess from substitute inputs. Do not use another variant's classes, compile a whole source set to replace missing classes, or silently use a neighbouring source set's model to assemble a classpath.
- The only permitted borrowing is the same variant's build outputs from another worktree of the same repository, most recently built first.
- When required outputs are missing, tell the agent at the edit what is unbuilt and which task builds it. For example: `Release classes are missing; run :library:compileReleaseKotlin.`
- Silence that looks like a pass is the worst outcome; a degraded result without a reason is the next worst.
- Keep suppressions as narrow as their cause. If a compiler error is spurious only with plugin A loaded without plugin B, suppress it only in that combination, never for every file.

See the [worker README](worker/README.md) for current behavior and limits.

## Read the build's declarations

- Read tasks by type, declared inputs and outputs, and resolved configurations. Do not reconstruct paths from naming conventions. See the [sync README](sync/README.md) for the model and reader contracts.
- Hard-code a directory or task name only when the build exposes no declaration to read. Document the plugin and version where the name was observed, and test against a real build using that plugin. Writing `build/classes/example` into a unit-test fixture and reading it back is not evidence of a plugin's layout.
- Represent each concept directly. Do not pass a source-set name as a variant to obtain a task name, or add an empty suffix to make a different naming scheme match. Add a source-set or naming-scheme concept instead.
- Worker settings come from the environment at startup and belong in [bin/README.md](bin/README.md#settings). Do not add command-line flags for them: hooks usually start the worker without flags.
- Remove the cause before adding a setting. If repeated strings make a stored file outgrow a cache, deduplicate the strings instead of adding a cache-size setting.

## Evidence for a change

Describe what was observed and what is observed after the change. Every change to the information an agent receives needs:

1. A test that fails on the old code and passes on the new code. Run it against the old code and report that result.
2. A reproduction on a real project: identify the file, each analyzer's answer before and after, and the Gradle task's answer for that file. Use [against-gradle](regression/README.md#checking-the-answers-against-gradle) for the comparison.
3. A plain list of what was not verified. For example: `Instrumented-test sources were not checked.`

Report failures as they occur. Name skipped checks as skipped.

## Validation before proposing a change

Run this from the repository root:

```sh
./gradlew spotlessCheck check
```

- ktlint, run by `spotlessCheck`, enforces code style.
- detekt, run by `check`, enforces practices that rules can express, including several under [Tests](#tests). See its [rules and how a permitted use is marked](buildSrc/README.md#static-analysis). There are no baselines: fix a finding, or mark its declaration when the reported use is the purpose of the code. A rule whose findings are only ever marked is turned off instead. A JSON tree may be carried and decoded into a `@Serializable` class without a mark; [reading into one or building one by hand](buildSrc/README.md#json-trees) is what `NoRawJson` reports.
- `check` runs every module's tests and the [regression commands](regression/README.md) as a JUnit suite, against an installation it builds for them on a port of its own. Each check in a command is a test.
- A build below its coverage floors fails `check`; see [Coverage.kt](buildSrc/src/main/kotlin/Coverage.kt).
- The regression commands need an Android SDK, and the scripted agent sessions also need Claude Code with entangler's hooks installed for it, pi with a compatible Node version, and OpenCode. A command whose requirements your machine does not meet is skipped and named in the test report: say so in the pull request. When `CI` is set, it fails instead.
- Never run `bin/entangle install`, `bin/entangle reinstall` or `bin/entangle update` from a development clone against a live installation.

## Tests

- Use JUnit Jupiter and Truth.
- Keep tests deterministic. To prove a timer does not fire, set a long deadline and cancel it, or inject a clock; do not sleep. To wait for another thread or process, use `await` from `harness-api`'s test fixtures.
- Write test names as sentences in backticks, such as `missing classes report the compile task`.
- Test observable behavior, not implementation constants. Assert that missing outputs produce a message naming the build task, rather than asserting the value of a task-name constant.

## Documentation and history

- Update the module's README in the same commit as a behavior change. Use the [repository README](README.md#where-to-read-more) to find module documentation.
- Write commit subjects as sentences stating the new behavior, such as `Missing classes report the compile task`. In the body, describe what was observed and what happens now. Do not add co-author trailers.
- In the pull request body, state the observed problem, the evidence required above and what remains unverified.

## Boundaries

- Record file paths and analyzer messages in the event log, never file content.
- Install no git hooks.
- Add or remove only entangler's own entries in a harness's configuration.
- Never make a hook wait on Gradle. Measure the hook path when changing it: the target is around a millisecond at the median, with warm analysis in the tens of milliseconds. See the [published measurements](README.md#performance) for current results and measurement conditions.
