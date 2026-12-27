# Lint bridge

Runs lint's command-line entry point on supplied content and retains compiler environments. Requests in different environments can overlap; requests within one take turns. A thrown run disposes its environment. A run that did not analyze the supplied content fails.

`PooledMain` extends lint's package-private client. It uses `Scope.infer` on the listed files, adds `JAVA_FILE` for Kotlin scripts and `ALL_RESOURCE_FILES` when the request supplies the module's resources. Lint selects detectors through `Implementation.isAdequate` and handles configuration, suppression and reporting. The worker prepares the project and reads the report.

Implements [LintProtocol](../bridge-protocol/src/main/kotlin/com/toasttab/entangler/bridge/protocol/Lint.kt). See [shared helpers](../bridge-shared/README.md) and [worker limits](../worker/README.md#limits) for compiler state and file coverage.
