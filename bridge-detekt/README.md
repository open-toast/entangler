# Detekt bridge

Runs detekt on an in-memory Kotlin file, keeping rules, plugin class loaders and compiler setups between requests. Rule execution, suppression, path filters and baseline matching use detekt's code.

- Syntax-only requests can share a setup concurrently. Type-resolution requests take turns; a failed setup is closed and rebuilt on the next request.
- Type resolution returns syntax or compiler errors without running rules on that content. `SEALED_INHERITOR_IN_DIFFERENT_MODULE` is ignored because the file sits beside its own compiled module.
- The baseline is applied per request. The bridge returns unsuppressed `Error` issues, and the worker marks compiler errors as degraded.
- A task with no configs uses detekt's defaults. A missing named config skips analysis until it returns or the build is synced without it.

Implements [DetektProtocol](../bridge-protocol/src/main/kotlin/com/toasttab/entangler/bridge/protocol/Detekt.kt), using [shared compiler helpers](../bridge-shared/README.md). Classpaths and sibling-source limits are in [worker](../worker/README.md#limits).
