# Bridge protocol

A bridge is a class inside an analyzer's class loader that the worker calls to run that analyzer in process. This module holds what the two sides share: for each analyzer, an interface the bridge implements and the request and reply classes it takes and returns.

| Analyzer | Interface | Source |
|---|---|---|
| detekt | `DetektProtocol` | [Detekt.kt](src/main/kotlin/com/toasttab/entangler/bridge/protocol/Detekt.kt) |
| Android lint | `LintProtocol` | [Lint.kt](src/main/kotlin/com/toasttab/entangler/bridge/protocol/Lint.kt) |
| Spotless | `SpotlessProtocol` | [Spotless.kt](src/main/kotlin/com/toasttab/entangler/bridge/protocol/Spotless.kt) |

A bridge's loader gets these classes from the worker's loader, and nothing else of the worker's, so a request the worker builds is an object of the class the bridge reads. The two sides run different Kotlin runtimes, so:

- a signature here names only JDK types and the protocol's own, and
- a constructor has no default arguments, which would put a type of the Kotlin runtime into its signature.

`ProtocolTest` checks both. The worker's side is in [class loaders and bridges](../worker/README.md#class-loaders-and-bridges).
