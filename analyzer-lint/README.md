# Android lint analyzer

Runs Android lint on one Kotlin file, one of a module's own Gradle scripts or one of its XML resource files, with the version, configuration, baseline and custom checks specified by the module's build. Registered as `lint`, it is the costliest analyzer to run.

| Half | Sources | Runs in |
|---|---|---|
| Planning: `LintAnalyzer`, `Manifests`, `LintBaseline` | `src` | The worker's class loader |
| Settings: `LintSettings` | `src`, package `settings` | The worker's class loader, shared with the tool half |
| Tool: `LintTool`, `PooledMain` and what serves files from memory | `tool`, built as `analyzer-lint-tool.jar` | A class loader over the lint jars the build resolved |

See the [analyzer API](../analyzer-api/README.md#the-two-halves-of-an-analyzer) for how the halves talk.

## Planning

Lint receives the file as a one-module project in a tree retained for its classpath. One run holds the tree at a time. The module's lint options, classpath and SDK come from the [lint model](../worker/README.md#workspace-workspace) the build wrote.

- A Kotlin file is linted once for each variant requested by the checkout's commands, or for the usual variant if none was requested. Sources the lint options exclude are not linted.
- A resource file is supplied with the other XML resource files of its source set and of `main`.
- Up to 24 Kotlin files from the module that the file references are supplied as source.
- The baseline is a [slice](../worker/README.md#baselines-and-git) of the build's: the issues with a location in a file of the same name.

| Kept | Key |
|---|---|
| Lint environment | Classpath, including lint-model and build-output timestamps |
| Lint's view of a module's resources | The file names in the module's resource directories and the contents of the XML files |

A reply becomes a verdict:

- A report with lint's own `LintError` is `FAILED`, as is a run without a report.
- An `UNSURE` reply is `DEGRADED`: the file's lint findings are withheld until a build merges the manifests again.
- Otherwise the findings are the `Error` and `Fatal` issues at a line of the file. Issues about the baseline or the checks lint loaded are left out. So is a `MissingClass` in a resource file whose class a source file of the module is named after.

### The manifest lint reads

A lint task reads the manifest its build has just merged. No build runs here, so lint is given one of these:

| Module | Manifest given | Sure |
|---|---|---|
| A library with one manifest or none | The manifest as it is in the checkout, with the package and SDK levels the lint model names | Always: nothing else is merged into a library's manifest |
| Any other module: an application, or a library with a manifest per build type or flavor | What a build last merged, in this worktree or another | While its own manifests, and for a module that is not a library the main manifests of the modules it uses, hold what they did in the checkout that merged them and were not written after the merge, or hold again what they were seen to hold when they had not been |

When it is not sure, lint is not told that it was given a manifest, so the checks that need one beside the file are left out, and a run in which a check reads the merged manifest is `DEGRADED` with the reason. Every manifest that decides this is part of the run's fingerprint.

## Tool half

`LintTool` runs lint's command-line entry point on supplied content and retains compiler environments. Requests in different environments can overlap; requests within one take turns. A run that throws disposes its environment. A run that did not analyze the supplied content fails.

`PooledMain` extends lint's package-private client. It uses `Scope.infer` on the listed files, adds `JAVA_FILE` for Kotlin scripts and `ALL_RESOURCE_FILES` when the request supplies the module's resources. Lint selects detectors through `Implementation.isAdequate` and handles configuration, suppression and reporting. The planning half prepares the project, and the tool half reads lint's report with the JDK's XML parser, which refuses a document type.

| Run | Reply |
|---|---|
| Lint wrote no report | `UNABLE`, with lint's exit code |
| A check read the merged manifest, and the request says the manifest may be out of date | `UNSURE`, with the reason |
| Any other | `TOLD`, with every issue in the report as a finding at lint's severity |

An issue whose check requested partial results has no line number. Partial results let a check gather findings across an application's modules.

The supplied content is served from memory in a module of its own, together with the other Kotlin files of its module that the request supplies. Four parts make lint treat those files as it treats source on disk:

| Part | What it does |
|---|---|
| `InMemoryResolution` | Resolves a reference to what Java sees of a declaration in those files |
| `InMemoryClasses` | Answers for the classes those files declare when a class is looked up by qualified name, ahead of the project's source roots and classpath |
| `DirectoryReaders` | Names the checks to leave out because they list the module's files |
| `AnsweredFolders` | Supplies lint's project with the module's test and test-fixture source folders |

The project's manifest is the one the planning half decided a build would merge, and lint reads it as the merged manifest. When the request says it may be out of date, `MANIFEST` is taken out of the scope.

For a Kotlin file the settings also carry what the build's lint task gives lint beside the classpath:

| Setting | Use |
|---|---|
| `sourceSet` | Sets the file's `SourceSetType` and whether it is a test source. Test fixtures are listed as main sources so that every check runs, and marked as test sources |
| `resources`, `resourcesStamp` | Resource directories read into one repository per environment, kept until the stamp changes. It answers every project scope; the framework's resources stay lint's own |
| `partial` | Set for a file of test sources or test fixtures. Lint runs twice, as a build's analysis and report tasks do: `--analyze-only` with no resources, then `--report-only` against `resources`, reading what the first run kept in this directory |
| `backported` | The build's lists of desugared methods, read once per environment and attached to the project for the file's source set |
| `folders` | The unit-test, instrumented-test and test-fixture source directories the file's lint model lists that exist. Lint's project answers with them, as a lint task's does |

The repository records each resource lookup by a check that returns no items. An incident is dropped when its issue is one whose check reads resource files when a run has them, that check asked in vain for a resource, and the code the incident is about names that resource. A build's lint task hands such a check the module's resource files, and the check concludes nothing there about a resource whose file it was not handed.

Lint's `Project` answers for those three kinds of folders with an empty list unless it was built from a Gradle lint model, and a project read from a descriptor cannot be told them. `AnsweredFolders` defines `Project` from lint's own class with the three getters wrapped, before anything in the class loader uses it: a getter returns the list `PooledMain` put on the project, else lint's own answer. Each directory is given where it is in the checkout, and the one the file is in also where the kept tree holds it, which is the path lint and the file's syntax tree name the file by. A lint version whose `Project` lacks a getter is reported once in `worker.out` and keeps lint's answers.

`InMemoryResolution` stands in for Kotlin UAST's resolution service. UAST resolves a reference to what Java sees of a declaration only when the declaration is in a source module, and the supplied content is in a module of its own. Without it a reference to a property, parameter, local variable or local function of the file under analysis resolves to Kotlin syntax, which checks that follow references do not read.

`InMemoryClasses` is a class finder registered ahead of the project's own. A supertype or an expression's type is resolved by qualified name, so without it a class of those files is found as the build last compiled it, or not at all in a new file, and a check keyed on a superclass stops at a base class declared in the same file. The names concerned are removed from the facade's record of found classes when the files are set and cleared. That record is reached by field name; a version without the field is reported once in `worker.out` and its entries stay.

`DirectoryReaders` reads each detector's code with ASM. A check is left out of the run when its detector's class, or a class nested in it, both asks the project for its directory or its source directories and lists or walks a directory. The project a run describes holds one file of the module, so such a check would conclude from a module that is all but empty. The reply does not name the left-out issues. Detectors that list files through another class are not recognized. Detectors that list only resource or asset directories are not counted.

See [shared helpers](../tool-shared/README.md) for compiler state.

## Sync half

`analyzer-lint/sync` holds `LintReader`, the [reader](../sync/README.md#readers) that runs in the synced build and reports its version, settings, checks, the jars it runs from and the variants its tasks run for; see [what the model holds](../sync/README.md#what-the-model-holds). `LintSections` reads the section back into this module's wiring types.

## Limits

- A file is linted as its own module's lint task lints it: against that module's manifest, SDK levels and lint settings. A project that sets `checkDependencies` lints the modules it depends on again as part of itself, and may find there what their own tasks do not. That second judgment is not repeated here, and no advice is given about such a project's lint task when the branch changes files outside it.
- A check that collects data across files and judges the whole application has data from only one file here, so its issue's findings are left out. A check that judges an application by its build, such as its ProGuard files or its dependencies' manifests and rules, sees none of that here.
- Lint's project holds the file under analysis and nothing else of its module. A lint check whose detector lists the files of the module's directory or source directories is left out without a note on the analysis. A lint task finds those. Lint here covers Kotlin files, a module's own Gradle scripts and the XML resource files of its source sets, such as values, layouts, drawables and menus. It does not cover Java, Android manifests or resources that are not XML; compilation and tests are outside entangler.
- For a Kotlin file of a module's main sources lint looks resources up in the module's own resource directories, as the module's lint task does: string formats, view ids and layouts of another module or a library are not there. A file of test sources or test fixtures is analyzed with no resources, as in the build, where each of those source sets is analyzed on its own. A check that defers a finding for want of them, such as `MissingInflatedId`, settles it against the main sources' resources in the report, and a check that does not, such as `StringFormatMatches`, reports nothing. The build gives those source sets the module's resource classes only where their lint model lists them, so where it lists none a reference to `R` does not resolve for lint here either. A finding about code that names a resource is left out when its check reads resource files in a build, asked the module's resources for that resource and was given nothing: the lint task hands the check no file for it and so reports nothing of it.
- The build's own list of desugared methods is used only when it desugars the core library. Otherwise lint's bundled list of backported methods stands in for it.
- Lint is told the scope of what it was given, inferred as an editor's lint infers it for an open file. Each lint issue declares the scopes it can be told from, so lint leaves out the checks that need more: for a Kotlin file or a resource file, those that need a module's sources and resources together, such as `InconsistentLayout` and `UnusedResources`. A lint task finds those.
- A resource file is given with the other XML resource files of its source set and of `main`, and lint is told it has all the module's resources. Checks across them, such as `UnknownId`, `NotSibling` and `DuplicateIncludedIds`, run on that set, and only findings in the file itself are reported. Ids that only a dependency declares are not there, as they are not for a module's lint task. The classes a resource file names are looked up on the module's classpath. A `MissingClass` whose class a source file of the module is named after is left out, because lint is given no sources with a resource file.

See the [worker limits](../worker/README.md#limits) for limits shared with detekt's type resolution.
