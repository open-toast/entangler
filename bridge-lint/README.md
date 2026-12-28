# Lint bridge

Runs lint's command-line entry point on supplied content and retains compiler environments. Requests in different environments can overlap; requests within one take turns. A thrown run disposes its environment. A run that did not analyze the supplied content fails.

`PooledMain` extends lint's package-private client. It uses `Scope.infer` on the listed files, adds `JAVA_FILE` for Kotlin scripts and `ALL_RESOURCE_FILES` when the request supplies the module's resources. Lint selects detectors through `Implementation.isAdequate` and handles configuration, suppression and reporting. The worker prepares the project and reads the report.

The supplied content is served from memory in a module of its own, together with the other Kotlin files of its module that the request supplies. Three parts make lint treat those files as it treats source on disk:

| Part | What it does |
|---|---|
| `InMemoryResolution` | Resolves a reference to what Java sees of a declaration in those files |
| `InMemoryClasses` | Answers for the classes those files declare when a class is looked up by qualified name, ahead of the project's source roots and classpath |
| `DirectoryReaders` | Names the checks to leave out because they list the module's files |

The project's manifest is the one the worker decided a build would merge, and lint reads it as the merged manifest. When the request says it may be out of date, `MANIFEST` is taken out of the scope. The reply says whether a check asked for the merged manifest and which issues' checks asked for partial results, which is how a check gathers what it finds across the modules of an application. The worker [declines or leaves those out](../worker/README.md#the-manifest-lint-reads).

For a Kotlin file the request also carries what the build's lint task gives lint beside the classpath:

| Request | Use |
|---|---|
| `sourceSet` | Sets the file's `SourceSetType` and whether it is a test source. Test fixtures are listed as main sources so that every check runs, and marked as test sources |
| `resources`, `resourcesStamp` | Resource directories read into one repository per environment, kept until the stamp changes. It answers every project scope; the framework's resources stay lint's own |
| `backported` | The build's lists of desugared methods, read once per environment and attached to the project for the file's source set |

An `InflateParams` incident for a layout the repository does not have is dropped: with sources and resources together lint reports it only for a layout it has read.

`InMemoryResolution` stands in for Kotlin UAST's resolution service. UAST resolves a reference to what Java sees of a declaration only when the declaration is in a source module, and the supplied content is in a module of its own. Without it a reference to a property, parameter, local variable or local function of the file under analysis resolves to Kotlin syntax, which checks that follow references do not read.

`InMemoryClasses` is a class finder registered ahead of the project's own. A supertype or an expression's type is resolved by qualified name, so without it a class of those files is found as the build last compiled it, or not at all in a new file, and a check keyed on a superclass stops at a base class declared in the same file. The names concerned are removed from the facade's record of found classes when the files are set and cleared. That record is reached by field name; a version without the field is reported once in `worker.out` and its entries stay.

`DirectoryReaders` reads each detector's code with ASM. A check is left out of the run when its detector's class, or a class nested in it, both asks the project for its directory or its source directories and lists or walks a directory. The project a run describes holds one file of the module, so such a check would conclude from a module that is all but empty. The reply names the left-out issues that have error severity. A detector that lists files through another class is not recognized, and one that lists only resource or asset directories is not counted.

Implements [LintProtocol](../bridge-protocol/src/main/kotlin/com/toasttab/entangler/bridge/protocol/Lint.kt). See [shared helpers](../bridge-shared/README.md) and [worker limits](../worker/README.md#limits) for compiler state and file coverage.
