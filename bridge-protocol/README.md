# Bridge protocol

A bridge is a class inside an analyzer's class loader that the worker calls to run that analyzer in process. These are the types the two sides share:

```kotlin
typealias Request = Map<String, Any?>
typealias Reply = Map<String, Any?>
typealias Bridge = java.util.function.Function<Request, Reply>
```

They are aliases over JDK types because a bridge is loaded apart from the worker and shares no other class with it. Every value in a request or a reply is a JDK type for the same reason.

Each bridge documents its own keys: [detekt](../bridge-detekt/README.md#protocol), [lint](../bridge-lint/README.md#protocol) and [Spotless](../bridge-spotless/README.md#protocol). The worker's side is in [class loaders and bridges](../worker/README.md#class-loaders-and-bridges).
