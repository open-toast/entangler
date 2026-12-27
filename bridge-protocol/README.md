# Bridge protocol

Interfaces and request/reply types shared by the worker and isolated analyzer loaders.

| Contract | Operations |
|---|---|
| [DetektProtocol](src/main/kotlin/com/toasttab/entangler/bridge/protocol/Detekt.kt) | Analyze content; trim, release and count setups by analysis mode |
| [LintProtocol](src/main/kotlin/com/toasttab/entangler/bridge/protocol/Lint.kt) | Analyze content; trim, release and count environments |
| [SpotlessProtocol](src/main/kotlin/com/toasttab/entangler/bridge/protocol/Spotless.kt) | Format content; return changes, uncorrectable lints and failures, or an unreadable-step result |

Both sides load protocol classes from the worker. Public signatures use JDK and protocol types; constructor defaults that introduce Kotlin runtime types are excluded. `ProtocolTest` checks this boundary. See [class loaders and bridges](../worker/README.md#class-loaders-and-bridges).
