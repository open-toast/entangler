# Lint bridge

Runs lint's command-line entry point on supplied content and retains compiler environments. Requests in different environments can overlap; requests within one take turns. A thrown run disposes its environment. A run that did not analyze the supplied content fails.

`PooledMain` extends lint's package-private client. It uses `Scope.infer` on the listed files, adds `JAVA_FILE` for Kotlin scripts and `ALL_RESOURCE_FILES` when the request supplies the module's resources. Lint selects detectors through `Implementation.isAdequate` and handles configuration, suppression and reporting. The worker prepares the project and reads the report.

The project's manifest is the one the worker decided a build would merge, and lint reads it as the merged manifest. When the request says it may be out of date, `MANIFEST` is taken out of the scope. The reply says whether a check asked for the merged manifest and which issues' checks asked for partial results, which is how a check gathers what it finds across the modules of an application. The worker [declines or leaves those out](../worker/README.md#the-manifest-lint-reads).

`InMemoryResolution` stands in for Kotlin UAST's resolution service. UAST resolves a reference to what Java sees of a declaration only when the declaration is in a source module, and the supplied content is in a module of its own. Without it a reference to a property, parameter, local variable or local function of the file under analysis resolves to Kotlin syntax, which checks that follow references do not read.

Implements [LintProtocol](../bridge-protocol/src/main/kotlin/com/toasttab/entangler/bridge/protocol/Lint.kt). See [shared helpers](../bridge-shared/README.md) and [worker limits](../worker/README.md#limits) for compiler state and file coverage.
