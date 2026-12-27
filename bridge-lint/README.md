# Lint bridge

Runs lint's command-line flow on one in-memory file, which is a Kotlin file, one of a module's own Gradle scripts or an XML resource file, and keeps the compiler environment between requests. Different environments run concurrently; requests within one take turns.

`PooledMain` lives in lint's package to extend its package-private client. It sets the request's scope to what `Scope.infer` makes of the listed files, adds `JAVA_FILE` for a Kotlin script and `ALL_RESOURCE_FILES` when the worker lists a module's resources, so lint's own `Implementation.isAdequate` selects the checks. Argument parsing, detectors, configuration, suppression and reporting stay lint's. The worker prepares the project and reads the report. A run in which lint did not analyze the supplied content fails. A thrown run disposes its environment.

Implements [LintProtocol](../bridge-protocol/src/main/kotlin/com/toasttab/entangler/bridge/protocol/Lint.kt), using [shared compiler helpers](../bridge-shared/README.md). Coverage limits are in [worker](../worker/README.md#limits).
