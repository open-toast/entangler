# Lint bridge

Runs lint's command-line flow on one in-memory Kotlin file and keeps the compiler environment between requests. Different environments run concurrently; requests within one take turns.

`PooledMain` lives in lint's package to extend its package-private client. Argument parsing, detectors, configuration, suppression and reporting stay lint's. The worker prepares the project and reads the report, rejecting a reply unless lint analyzed the supplied content. A thrown run disposes its environment.

Implements [LintProtocol](../bridge-protocol/src/main/kotlin/com/toasttab/entangler/bridge/protocol/Lint.kt), using [shared compiler helpers](../bridge-shared/README.md). Coverage limits are in [worker](../worker/README.md#limits).
