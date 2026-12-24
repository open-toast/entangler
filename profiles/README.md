# Repository profiles

A profile is JSON naming a repository's analysis inputs and build-output locations. Register its filename without `.json`, for example `bin/entangler register <main checkout> largeapp`. Paths are relative to a worktree unless noted. Analyzer versions are keys in the worktree's version catalog, not pinned versions in this repository.

The table covers every key in [largeapp.json](largeapp.json). Parsing and defaults live in `worker`'s `workspace/Profile.kt`.

| Key | Meaning |
|---|---|
| `name` | Profile name |
| `exclude` | Worktree-relative path prefixes excluded from analysis |
| `versionCatalog` | TOML catalog holding analyzer and compose-rule versions |
| `models` | Lint-model and compiled-output lookup configuration |
| `models.variants` | Build variants, most preferred first |
| `models.locations` | Model directories relative to a module, most preferred first; models name their own covered source directories |
| `models.fallbackClasses` | Main compiled-output locations for modules without a lint model |
| `models.dependencyJars` | Ordered sets of jars a module builds for dependents, most specific first; prefer a complete current set to class directories |
| `detekt` | Detekt configuration; `light` is syntax analysis and `full` enables type resolution |
| `detekt.version` | Detekt version-catalog key |
| `detekt.composeVersion` | Compose-rule version-catalog key |
| `detekt.composeMarker` | Build-script marker identifying modules that use compose rules |
| `detekt.jvmTarget` | JVM target for analysis |
| `detekt.rules`, `detekt.rules.path` | Custom rule artifact and its worktree-relative jar path |
| `detekt.light`, `detekt.full` | Separate mode inputs, with the keys below |
| `detekt.{light,full}.files` | Regex scopes matched against worktree-relative paths with `containsMatchIn` |
| `detekt.{light,full}.configs` | Configuration paths; a named config absent from the worktree's commit is omitted |
| `detekt.{light,full}.composeConfig` | Additional config for compose modules |
| `detekt.{light,full}.baseline` | Accepted findings to suppress |
| `detekt.{light,full}.buildUponDefaultConfig` | Merge configuration with detekt defaults |
| `lint` | Android lint inputs |
| `lint.version` | Lint version-catalog key |
| `lint.files` | Regex scopes matched against worktree-relative paths |
| `lint.checks`, `lint.checks.path` | Custom check artifact and its worktree-relative jar path |
| `lint.config` | Repository lint configuration |
| `lint.baseline` | Accepted lint findings to suppress |
| `lint.ignoredIssues` | Issue IDs excluded from reported findings |
| `ktlint` | Spotless-style ktlint inputs |
| `ktlint.version` | Ktlint version-catalog key |
| `ktlint.files` | Regex scopes matched against worktree-relative paths |
| `ktlint.rules`, `ktlint.rules.path` | Custom rule artifact and its worktree-relative jar path |
| `ktlint.editorConfig` | Repository editor configuration |
| `tasks` | Gradle tasks that repeat the analyzers, one entry per group of tasks |
| `tasks[].names` | Task names without a project path |
| `tasks[].analyzers` | Analyzers the tasks repeat: `ktlint`, `detekt`, `detekt-tr` or `lint` |
| `tasks[].formats` | The tasks rewrite files, so a command that asks for one is not told its analyzers' findings |
| `tasks[].alsoReads` | Regexes for files the tasks read and the analyzers do not. Nothing is said about the tasks on a branch that changes one |
| `repoChecks` | Built repository-check integration |
| `repoChecks.distribution`, `repoChecks.distribution.path` | Artifact and directory containing the check distribution's jars |
| `repoChecks.checksHolder` | Class holding the repository's checks |
| `repoChecks.contextClass` | Repository context class used to invoke checks |

Model paths expand `{variant}` and `{Variant}` for each configured variant; the latter capitalizes its first character. Dependency jar paths also expand `{name}` to the module directory name.

A source set needs no profile entry when a discovered model names its source directory. The profile locates models; it does not generate them. Missing custom artifacts and models can be borrowed from built worktrees. See [worker](../worker/README.md#workspace-workspace) for classpath selection and rebuild detection.
