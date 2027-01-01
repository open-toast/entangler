# Android lint analyzer

Runs Android lint on one Kotlin file, one of a module's own Gradle scripts or one of its XML resource files, with the version, configuration, baseline and custom checks specified by the module's build. Registered as `lint`, it is the costliest analyzer to run.

| Half | Sources | Runs in |
|---|---|---|
| Planning: `LintAnalyzer`, `Manifests`, `LintBaseline` | `src` | The worker's class loader |
| Settings: `LintSettings` | `src`, package `settings` | The worker's class loader, shared with the tool half |
| Tool: `LintTool`, `PooledMain` and the in-memory file support | `tool`, built as `analyzer-lint-tool.jar` | A class loader over the lint jars the build resolved |

See the [analyzer API](../analyzer-api/README.md#the-two-halves-of-an-analyzer) for communication between the halves.

## Planning

The planning half creates a one-module project for the file in a directory tree cached by classpath. Only one run uses that tree at a time. The module's lint options, classpath and SDK come from the [lint model](../worker/README.md#workspace-workspace) the build wrote.

- A Kotlin file, a module's build script, an XML resource or a manifest that no synced project runs lint on is not covered, unless its build is [not synced as the checkout is](../sync/README.md#when-a-sync-runs): it is then skipped with `a build script changed since the build was synced: whether lint is run on the file is known once it is synced again`, and the sync is asked for.
- Lint checks a Kotlin file once per variant requested by the checkout’s commands, or for the usual variant if none was requested. It skips sources excluded by the lint options.
- The planning half supplies each resource file alongside the other XML resource files from its source set and `main`.
- The planning half also supplies up to 96 Kotlin source files referenced by the file from the same module: those its imports name, then those of its own package, then those of the packages it imports whole. It does not put the files the classes may be behind first, as [detekt with type resolution](../analyzer-detekt/README.md#planning) does.
- The baseline is a [slice](../worker/README.md#baselines-and-git) of the build’s baseline containing issues with a location in a file with the same name.

| Kept | Key |
|---|---|
| Lint environment | Classpath, including lint-model and build-output timestamps and the path, size and modification time of every file under its class directories |
| Lint's view of a module's resources | The file names in the module's resource directories and the contents of the XML files |

Within one span of work, such as a turn's end, the planning half lists each source and resource directory once and makes up a module's manifest once for all the files it plans. It names each file a Kotlin file is read beside by a hash, and reads a file only when the file system does not show that it holds what it held when last read. What the files hold is read when a run starts. If one holds something else by then, the run does nothing and returns `FAILED`, unsettled and outrun, with a note that names the file, and the worker [plans the file again](../worker/README.md#a-file-written-between-a-plan-and-its-run).

The planning half converts replies to verdicts:

- A report with lint's own `LintError` is `FAILED`, as is a run without a report.
- A Kotlin or resource file's run is `FAILED` and unsettled if a class directory on its classpath [no longer holds](../worker/README.md#workspace-workspace) what it held when the classpath was read. A kept environment does not notice a class added, deleted or compiled again, so the file needs another check, which uses a new environment.
- A Kotlin or resource file is not linted against classes changed just before they were listed, as [typed detekt is not](../analyzer-detekt/README.md#planning): what names a classpath names each class file by the time the file system last changed it, and a write within one step of the file system's clock could leave that time as it was, so lint could read other classes than its result is kept under. A plan whose classpath, for any variant lint is asked for, has something changed less than two seconds before it was listed reads that classpath again, and if that still holds is a run that does nothing: `FAILED` and unsettled, with the entry for the worker to watch and plan the file again. `entangle check` waits until the listing can answer and lints the file once more. A project script is linted whatever the listing says: lint reads nothing the module compiles against for it.
- An `UNSURE` reply is `DEGRADED`: the file's lint findings are withheld until a build merges the manifests again.
- A `TOLD` reply lists the issues lint could not check, and its note names them. The verdict carries the issues, the module and the task that checks them, and its note adds the task. The worker [tells the agent once](../worker/README.md) in a session. The task is the one that reports the file's variant, which the Android Gradle plugin 9.5.1 names `lint<Variant>`. If the sync named no such task, it is the task that runs only lint on the variant and on the fewest others.
- Otherwise, it reports `Error` and `Fatal` issues in the file. An issue lint reports for the file as a whole, without a line, is reported at line 0. It excludes issues about the baseline or loaded checks. It also excludes a `MissingClass` issue in a resource file if a source file in the module has the missing class’s name.

### The manifest lint reads

A manifest itself is not analyzed: what lint reports in one is left to the build. An `AndroidManifest.xml` of a module that runs lint is skipped, and the note names the module's task that does nothing but run lint, the first by name, as the one that reads it.

A lint task reads the manifest its build has just merged. entangler does not run a build, so the planning half supplies a manifest based on the module type:

| Module | Manifest | Validity |
|---|---|---|
| A library with one manifest or none | The checkout’s manifest, with the package and SDK levels from the lint model | Always: the library’s manifest has no other merge inputs |
| Any other module: an application, or a library with a manifest per build type or flavor | The last merged manifest from a build in this worktree or another | Valid while the merge inputs match those in the worktree that produced the merge and either have not been modified since the merge or match a previously verified state |

The merge inputs include the module’s own manifests. For non-library modules, they also include the main manifests of dependency modules.

If the planning half cannot verify the manifest, it excludes the manifest from lint’s declared scope. Lint then skips checks that require a manifest alongside the file. If a check reads the merged manifest anyway, the run returns `DEGRADED` with the reason. The run’s fingerprint includes every manifest used to determine validity.

## Tool half

`LintTool` runs lint's command-line entry point on supplied content and retains compiler environments. Requests in different environments can run concurrently. Requests in the same environment run one at a time. If a run throws, the tool half disposes of its environment. If a run did not analyze the supplied content, it fails.

`PooledMain` extends lint's package-private client. It uses `Scope.infer` on the listed files, adds `JAVA_FILE` for Kotlin scripts and `ALL_RESOURCE_FILES` when the request supplies the module's resources. Lint selects detectors through `Implementation.isAdequate` and handles configuration, suppression and reporting. The planning half prepares the project. The tool half reads lint’s report with the JDK’s XML parser and rejects documents with a document type declaration.

| Run | Reply |
|---|---|
| Lint wrote no report | `UNABLE`, with lint's exit code |
| A check read the merged manifest, and the request says the manifest may be out of date | `UNSURE`, with the reason |
| Any other | `TOLD`, with every issue in the report as a finding at lint's severity, except those of a check that listed the module's files or asked for what [the build's lint model](#the-builds-lint-model) does not say here. The note names the ones among them that fail a build |

A run that builds an environment fails when the environment does not hold a jar of its classpath as the jar is: one that could not be opened when it was first read, which is otherwise kept for every environment as a jar that holds nothing, or one read again while the environment was built. Lint reports no compiler errors, so a check that resolved nothing in such a jar would find nothing and the file would be told as in order. The environment is closed and not kept, and the next one built reads every jar again.

The Kotlin files a request supplies are read as source while the classpath can hold the classes the last build compiled of them. A call that fits both a function of a supplied file and its compiled copy, as after a parameter with a default value was added, resolves to the compiled one. A check then reads the copy's annotations and parameters, and reports what a build would not or misses what a build reports. Once the file is read, the tool half looks at what each of its references resolved to, with the helper [typed detekt uses](../analyzer-detekt/README.md#tool-half). When one resolved to the compiled copy of a supplied file, lint is given nothing of the file to check, the environment is closed, and the file is linted again in an environment that keeps that class from its libraries, in a class directory or a jar.

- Lint runs at most three times for a request. When a copy still wins in the third run, or the environment can keep nothing from its libraries, the reply is `UNABLE` and names the copy and the file, and the result is `FAILED` with that note.
- A hidden copy stays hidden in the rebuilt environment for every later request of the module, so one rebuild serves files that were given the source and files that were not. A hidden copy's declarations are gone for every file, so the tool half reads its source from disk with every request that was not given it, whether or not the file names anything in it. This covers a file that names more than 96 files, an operator or other convention call, and a source whose directory does not match its package. The read source is the file as it is on disk at that moment, and a result kept for the file is not redone when that source changes later.
- When a hidden copy's source cannot be read, the reply is `UNABLE` with `lint skipped the file: the stale class <class> is hidden, and its source <path> could not be read`, and the result is `FAILED` with that note until the classes are rebuilt.
- No class is hidden before one has won. The files read beside a file differ from file to file, and an environment that is to hide another set of classes has to be built again.
- A class a supplied file declares is not read from its copy: `InMemoryClasses` finds it by name first, also when a compiled class names it as a return type.

Issues from checks that requested partial results have no file or line number, so the planning half leaves them out. Partial results let a check gather findings across an application's modules.

The tool half serves the supplied content from memory in a separate module, alongside any other Kotlin files the request supplies from the same module. Four components make lint handle these files like source files on disk:

| Part | What it does |
|---|---|
| `InMemoryResolution` | Resolves references to the Java representation of declarations in those files |
| `InMemoryClasses` | Resolves classes declared in those files by qualified name before searching the project’s source roots and classpath |
| `DirectoryReaders`, `Listing` | Identify the checks that list the module’s files, and those that did so in a run |
| `AnsweredFolders` | Supplies lint's project with the module's test and test-fixture source folders |

If the request marks the manifest as potentially outdated, the tool half removes `MANIFEST` from the scope.

For Kotlin files, the settings include the additional inputs the build’s lint task supplies alongside the classpath:

| Setting | Use |
|---|---|
| `sourceSet` | Sets the file's `SourceSetType` and whether it is a test source. Test fixtures are listed as main sources so that every check runs, and marked as test sources |
| `resources`, `resourcesStamp` | Resource directories read into one repository per environment, kept until the stamp changes. The repository handles every project scope; lint still supplies framework resources |
| `partial` | Enabled for test-source and test-fixture files. Lint runs twice, as a build's analysis and report tasks do: `--analyze-only` with no resources, then `--report-only` against `resources`, reading the results the first run stored in this directory |
| `backported` | The build's lists of desugared methods, read once per environment and attached to the project for the file's source set |
| `model`, `synced` | The directory of the build's lint model, and the jars a sync found the module to compile against since the model was written. See [the build's lint model](#the-builds-lint-model) |
| `folders` | Existing unit-test, instrumented-test and test-fixture source directories listed in the file’s lint model. Lint’s project exposes these directories just as the build’s lint task does |

The resource repository records lookups that return no items. The tool half drops an incident when all three conditions hold:

- The check reads resource files when they are available.
- The check looked up a resource but found nothing.
- The code flagged by the incident references that resource.

The build’s lint task supplies the module’s resource files to such checks. A check does not report on a resource if it did not receive that resource’s file.

Lint’s `Project` returns empty lists for those three folder types unless it was built from a Gradle lint model. A project loaded from a descriptor provides no way to set them. `AnsweredFolders` wraps the three getters in lint’s `Project` class before anything in the class loader uses it. Each getter returns the list supplied by `PooledMain`, falling back to lint’s original implementation.

The tool half supplies each directory’s checkout path. For the directory containing the file, it also supplies the path in the retained tree, where lint and the file’s syntax tree locate the file. If a lint version’s `Project` lacks a getter, the tool half reports that once in `worker.out` and uses lint’s original implementation.

`InMemoryResolution` replaces Kotlin UAST’s resolution service. UAST resolves references to the Java representation of a declaration only for declarations in source modules. The supplied content lives in a separate module. Without the replacement service, references to properties, parameters, local variables and local functions in the file resolve to Kotlin syntax. Checks that follow references cannot read that syntax.

`InMemoryClasses` is a class finder registered before the project’s own finder. Lint resolves supertypes and expression types by qualified name. Without this finder, lint sees the last compiled version of classes in the supplied files, or cannot find them if the file is new. A check that follows superclass relationships then stops at a base class declared in the same file.

A supplied file that is one of several a class is made of (`@file:JvmMultifileClass`) is also listed where the project looks up the files of such a class, which is among the files of its source roots by package. Without that the project makes no class of the file's top level: lint is given none of its functions and properties, and a call of one from another file resolves to nothing. The list is reached by name and the files are taken off it when the run ends. If a version lacks it, the tool half reports that once in `worker.out`.

When the tool half sets or clears the supplied files, it removes their class names from the facade’s cache of resolved classes. It accesses that cache by field name. If a version lacks the field, the tool half reports that once in `worker.out` and leaves the cache entries intact.

Lint's project holds the file under analysis and nothing else of its module, so a check that lists the module's files concludes something else here than in a build. The tool half runs such a check and withholds its findings only when it went to those files:

1. `DirectoryReaders` reads each detector's code with ASM. A detector lists the module's files if its class or a nested class both requests the project directory or source directories and lists or walks a directory.
2. `AnsweredFolders` also wraps `getDir`, `getReferenceDir`, `getJavaSourceFolders`, `getTestSourceFolders` and `getGeneratedSourceFolders`. Each wrapped getter tells `Listing` that it was called.
3. `Listing` reads the caller from the stack. If the caller is such a detector or a class nested in it, the check went to the module's files.
4. The reply leaves out every issue of a check that went there, and its note names those that fail a build.

A check that lists files only on some paths reports as it does in a build on the others. For example, a check that reads keep rules beside the source folders to settle a finding in an application never asks for them in a library, so its other findings are reported there.

If lint's `Project` could not be given the wrapped getters, the tool half disables every check whose detector lists the module's files, and the note names them all. This detection misses detectors that list files through another class and excludes detectors that list only resource or asset directories.

### The build's lint model

A build's lint task gives each check the variant of the module's lint model: the libraries the sources compile against by group, artifact and version, the module's own coordinates and the rest of what the build says of the variant. Checks such as `RestrictedApi` decide from it. A project loaded from a descriptor has no variant, so such a check reported nothing.

| Who asks lint's project for its build variant | Answer |
|---|---|
| A check, when the planning half supplied a model | The variant of that model, read once per environment with lint's own reader |
| A check, when there is no model | None. The reply leaves out the check's issues, and its note names those that fail a build |
| The lookup of what the build desugars | None. It reads the `backported` lists from lint's project |
| Lint's client | None, as before. With a variant the client would write partial results and caches into the build's directories |

1. The planning half supplies the model directory the classpath was read from when a lint model covers the sources and it is the model of the classpath's variant. A classpath derived for another variant, or for a source set no model covers, has none.
2. `AnsweredVariant` wraps `getBuildVariant` in the class of the descriptor's project before anything in the class loader uses it. If a lint version lacks the getter, every run replies `UNABLE`.
3. `ModelAsks` reads the stack. A check asks when a class of its detector, or one nested in it, is the nearest caller that is either a detector or lint's client.
4. Lint's evaluator finds a jar's library among the variant's dependencies by the jar's path. If the model lists no library for a jar that a sync found after the model was written, the check that asked is left out and named like one that had no model.

The verdict's note names the Gradle lint task, which writes the model again.

See [shared helpers](../tool-shared/README.md) for compiler state.

## Sync half

`analyzer-lint/sync` contains `LintReader`. This [reader](../sync/README.md#readers) runs in the synced build and reports its version, settings, checks, runtime jars and task variants. See [what the model holds](../sync/README.md#what-the-model-holds). `LintSections` reads the section back into this module's wiring types.

## Limits

- The analyzer checks each file against its own module’s manifest, SDK levels and lint settings, matching that module’s lint task. A project with `checkDependencies` enabled also lints dependency modules in its own context and may find issues their own tasks do not. entangler does not repeat those checks or offer advice about that project’s lint task when the branch changes files outside the project.
- Checks that collect data across files to evaluate the whole application have data from only one file here, so the analyzer excludes their findings. Checks that evaluate build inputs, such as ProGuard files or dependency manifests and rules, do not have those inputs here.
- Lint’s project contains only the file under analysis from its module. A check whose detector lists files in the module directory or source directories is reported only for a file where it did not list them. Otherwise the verdict stays `OK` for the other checks, and its note names the unchecked issues and the Gradle lint task that checks them. A check that lists files before reading any file is unchecked in every file. Lint here covers Kotlin files, a module's own Gradle scripts and the XML resource files of its source sets, such as values, layouts, drawables and menus. It does not cover Java, Android manifests or resources that are not XML; compilation and tests are outside entangler.
- For main-source Kotlin files, lint searches the module’s own resource directories, matching the module’s lint task. String formats, view ids and layouts from other modules or libraries are unavailable.
- Lint analyzes test-source and test-fixture files without resources, matching the build’s separate analysis of each source set. Checks that defer findings until resources are available, such as `MissingInflatedId`, resolve those findings against main-source resources during reporting. Checks that do not defer, such as `StringFormatMatches`, report nothing. The build supplies the module’s resource classes to those source sets only if their lint model lists them. Otherwise, references to `R` also fail to resolve here.
- The analyzer excludes a resource-reference finding if the check reads resource files in a build but its lookup found no matching resource. The lint task supplies no file for that resource, so the check reports nothing about it.
- Lint uses the build’s list of desugared methods only when the build desugars the core library. Otherwise, it uses its bundled list of backported methods.
- The tool half infers the scope of the supplied inputs as an editor does for an open file. Each lint issue declares the scopes needed to detect it. Lint skips checks that need more inputs, including checks requiring both module sources and resources, such as `InconsistentLayout` and `UnusedResources`. The Gradle lint task runs those checks.
- For a resource file, the planning half supplies the other XML resource files from its source set and `main`, and declares that lint has all module resources. Cross-resource checks, such as `UnknownId`, `NotSibling` and `DuplicateIncludedIds`, run on that set. The analyzer reports only findings in the target file. Ids declared only by dependencies are unavailable, matching the module’s lint task. Lint looks up referenced classes on the module’s classpath. The analyzer excludes a `MissingClass` issue if a module source file has the missing class’s name, because resource-file requests include no source files.
- Lint resolves other source sets and modules from the same compiled classes as type-resolution detekt, and reports no compiler errors. Where those classes are [behind their sources](../analyzer-detekt/README.md#classes-behind-their-sources), the worker withholds lint's findings for a file that type-resolution detekt also covers. Where type-resolution detekt found only compiler errors, the worker [tells lint's findings](../worker/README.md#findings) with what the compiler said. For a file it does not cover, lint analyzes against the older classes without saying so.

- A check is given the build's lint model only through lint's project and evaluator. `Project.dependsOn` and the other answers a project built from a Gradle lint model overrides still come from the descriptor's project. A sync reports the jars a module compiles against only when its build script is newer than its lint models, so a dependency added elsewhere, such as in a version catalog, is not known to be missing from the model.

See the [worker limits](../worker/README.md#limits) for limits shared with detekt's type resolution.
