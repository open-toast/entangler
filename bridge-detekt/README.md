# Detekt bridge

Runs detekt on in-memory Kotlin content using the build's rules, suppression, path filters and baseline matching.

- Cache setups by configuration, plugins and compiler inputs. Syntax-only requests can share a setup; type-resolution requests within a setup take turns.
- Rebuild a failed setup on its next request.
- Return unsuppressed `Error` issues after applying the request's baseline.
- With type resolution, return syntax or compiler errors without running rules. Ignore `SEALED_INHERITOR_IN_DIFFERENT_MODULE`.
- If content fails to compile beside supplied sibling sources, retry against the classpath alone and use that result if it compiles.
- An `errorsOnly` request checks compilation without running rules.

Implements [DetektProtocol](../bridge-protocol/src/main/kotlin/com/toasttab/entangler/bridge/protocol/Detekt.kt). See [shared helpers](../bridge-shared/README.md) and [worker limits](../worker/README.md#limits) for compiler state and source coverage.
