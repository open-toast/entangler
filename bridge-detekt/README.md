# Detekt bridge

Runs detekt on in-memory Kotlin content using the build's rules, suppression, path filters and baseline matching.

- Cache setups by configuration, plugins and compiler inputs. Syntax-only requests can share a setup; type-resolution requests within a setup take turns.
- Rebuild a failed setup on its next request.
- Return unsuppressed `Error` issues after applying the request's baseline.
- With type resolution, return syntax or compiler errors without running rules. Ignore `SEALED_INHERITOR_IN_DIFFERENT_MODULE`.
- With type resolution, compile with the request's language and API versions, compiler arguments and compiler plugins, which are those of the Kotlin compile task of the file's sources.
- If content fails to compile beside supplied sibling sources, retry against the classpath alone and use that result if it compiles.
- An `errorsOnly` request checks compilation without running rules.

## Compiler plugins

detekt's own task loads no compiler plugins and runs its rules whatever the compiler reports. The bridge loads them so that a compiler error here is one the compile task reports.

- Plugin jars load in a class loader of their own beside the compiler detekt runs on. Each `CompilerPluginRegistrar` they name registers its extensions for the setup's analysis session, after each `CommandLineProcessor` has taken its options.
- `kotlin.scripting` and `androidx.compose.compiler.plugins.kotlin` are not loaded. Scripting does nothing for a Kotlin source file. Compose declares nothing a source needs, and with it loaded a call to a composable function of the file is ambiguous with the function's compiled copy on the classpath. The errors only the Compose plugin reports, such as a composable call outside a composable function, are not returned.
- A plugin a build tool loads names the libraries the compiler bundles under the compiler's package, such as `org.jetbrains.kotlin.com.intellij`. Where detekt's compiler has such a library under its own name, the plugin's classes are loaded naming that.
- A plugin is built for one compiler version. One that fails to register is left out. A request that fails with plugins loaded closes the setup and is answered by one built without them, which is kept. If that fails too, the failure is the request's.
- An error that a plugin left out may account for is not returned, and the rules run.

| Plugin left out | Errors it accounts for |
|---|---|
| `org.jetbrains.kotlin.parcelize` | `ABSTRACT_MEMBER_NOT_IMPLEMENTED`, `ABSTRACT_CLASS_MEMBER_NOT_IMPLEMENTED` |
| Any other, plugins whose jars are not all there, and plugins closed after a failure | All |

Implements [DetektProtocol](../bridge-protocol/src/main/kotlin/com/toasttab/entangler/bridge/protocol/Detekt.kt). See [shared helpers](../bridge-shared/README.md) and [worker limits](../worker/README.md#limits) for compiler state and source coverage.
