# Bridge protocol

The worker and isolated analyzer class loaders share these interfaces and request/reply types. A bridge implements one interface inside its analyzer's loader.

| Analyzer | Contract |
|---|---|
| detekt | [Detekt.kt](src/main/kotlin/com/toasttab/entangler/bridge/protocol/Detekt.kt): analyze, trim and count setups |
| Android lint | [Lint.kt](src/main/kotlin/com/toasttab/entangler/bridge/protocol/Lint.kt): analyze, trim and count environments |
| Spotless | [Spotless.kt](src/main/kotlin/com/toasttab/entangler/bridge/protocol/Spotless.kt): format, returning content, lints and failures |

Both sides load these classes from the worker, so objects keep the same identity across loaders. Their Kotlin runtimes differ: public signatures use only JDK and protocol types, with no constructor defaults that would add Kotlin runtime types. `ProtocolTest` checks this boundary. See [class loaders and bridges](../worker/README.md#class-loaders-and-bridges).
