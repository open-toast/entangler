# Build conventions

Convention plugins configure the modules. The root build enables configuration cache and isolated projects. No module publishes artifacts.

| Plugin | Configuration |
|---|---|
| `entangler.kotlin` | JDK 27, JVM 21, warnings as errors, JUnit Jupiter, Truth, `entangler.lint` and a JaCoCo report of the lines the module's tests run |
| `entangler.serialization` | The Kotlin serialization compiler plugin, for a module with `@Serializable` classes |
| `entangler.lint` | Spotless with ktlint for sources under `src` and Kotlin scripts, a 145-character line limit, ktlint rules and the license header, and [detekt](#static-analysis) for every source set, run by `check` |
| `entangler.program` | `entangler.kotlin`, the `application` plugin with native access enabled, `worker-client` and Clikt; the module names its main class |
| `entangler.analyzer` | `entangler.kotlin`, `entangler.serialization`, `analyzer-api` and its signature checks for tests |
| `entangler.tool-half` | `entangler.kotlin` for a project nested in an analyzer module: a jar named after both, compiled against that module without packaging it |
| `entangler.sync-half` | `entangler.gradle-logic` for a project nested in an analyzer module: a jar named after both, compiled against `sync` without packaging it, and tested with `sync`'s test fixtures |
| `entangler.gradle-logic` | `entangler.kotlin`, Gradle API, JVM 17, Kotlin API 2.3 and a 95% JaCoCo line-coverage floor enforced by `check` |
| `entangler.benchmarks` | A `benchmarks` source set with kotlinx-benchmark, run as `./gradlew :worker:benchmark` |
| `entangler.root` | Formatting for root scripts, `buildSrc`, `tool-shared` and the version catalog, the license header on the files no module formats, and two JaCoCo line-coverage floors for the whole build enforced by `check`: 93% of the lines run by the modules' tests, and 97% with what the [regression suite](../regression/README.md) runs in its own JVM and in the worker it starts |

Spotless enforces the [Apache 2.0](../LICENSE) license header: `spotlessCheck` fails on a covered file without it and `spotlessApply` adds it.

| Files | Header | Placed above |
|---|---|---|
| Kotlin sources and scripts, `sync/*.gradle`, Kotlin under `regression/todo` | [`gradle/license-header-c-style`](../gradle/license-header-c-style) | The first line that is not blank |
| `bin/entangle*`, `bench/*.sh`, the version catalog, `gradle.properties`, `config/detekt.yml`, `regression/todo`'s `gradle.properties` and detekt configuration | [`gradle/license-header-hash-style`](../gradle/license-header-hash-style) | The first line that is not blank, after any `#!` line |

A file keeps the year its header has. The todo app's own Spotless does not ask for the header, so the outer build puts it on that app's files.

Run test tasks by name, for example `./gradlew :worker:test :sync:test`. Test JVM options and worker fixture arguments also reach mutation-test JVMs.

Kotlin modules expose an independent `mutate` task: `./gradlew :<module>:mutate`. It runs PIT at the [catalog version](../gradle/libs.versions.toml) with the module's tests and writes `build/reports/pitest`; `check` does not run it. There is no threshold or Kotlin filter, so reports include compiler-generated code. `analyzer-buf` has no tests to run.

## Static analysis

detekt analyzes each source set of every Kotlin module with the classpath it compiles against. It runs the rules [`config/detekt.yml`](../config/detekt.yml) turns on and no others: detekt's defaults are off. `buildSrc` is not analyzed.

| Command | Runs |
|---|---|
| `./gradlew detekt` | Every module's analysis, without tests |
| `./gradlew :worker:detektMain` | One source set of one module |
| `./gradlew :build-rules:test` | The tests of the rules in [`build-rules`](../build-rules) |

Reports are under each module's `build/reports/detekt`.

| Rule | Enforces |
|---|---|
| `BracesOnIfStatements` | An `if` with an `else` has braces on every branch when it spans lines, and none when it is on one line |
| `NoBracelessIf` | An `if` without an `else` has its body in braces |
| `UndocumentedPublicClass`, `UndocumentedPublicFunction`, `UndocumentedPublicProperty` | KDoc on public classes, functions and properties in main sources. A property named in its class's KDoc as `[name]` or `@property name` is documented. A companion object without a name needs none |
| `ForbiddenImport` | Tests use JUnit Jupiter and Truth: no `org.junit.Test`, `org.junit.Assert`, `kotlin.test`, AssertJ or Hamcrest |
| `ForbiddenMethodCall/sleep` | No `Thread.sleep` and no kotlinx `delay` in test sources |
| `ForbiddenMethodCall/clock` | No `Instant.now()`, `System.currentTimeMillis()` or `System.nanoTime()` in main sources: the time comes from a clock the class is given |
| `ExplicitGarbageCollectionCall` | No `System.gc()` and no `Runtime.getRuntime().gc()` |
| `ForbiddenComment` | No issue, ticket or pull request reference in a comment, such as `#1234`, `JIRA-123` or `PR 12`. A comment with `TODO` may have one |
| `NoCamelCaseTestName` | A JUnit test's name is a sentence in backticks |
| `NoRawJson` | No use of `JsonObject`, `JsonElement`, `JsonArray`, `JsonPrimitive`, `buildJsonObject`, `buildJsonArray` or `parseToJsonElement`: JSON is read and written as `@Serializable` classes |
| `NoByteArrayInDataClass` | No `ByteArray` parameter in a data class's constructor |
| `NoCompanionInTest` | No companion object in test sources, unless it holds a `@JvmStatic` declaration |
| `NoEmDash` | No em dash, U+2014, in a comment, KDoc or string literal |
| `NoDefaultOnInjected` | No default value on a function-typed parameter of a constructor in main sources |

`NoBracelessIf`, `NoCamelCaseTestName` and the five rules after it are the `entangler` rule set in `build-rules`. The others are detekt's own.

### Permitted uses

A rule has no allowlist of files and no module has a baseline: the build reads none, and a `detekt-baseline-<source set>.xml` beside a build script changes nothing. A use that is what the code is for is marked where it is.

| Mechanism | Where | Use it for |
|---|---|---|
| `@Suppress("<rule>")` | The narrowest declaration that holds the use: a function, a property or a constructor parameter, a class when most of it is that use, and `@file:Suppress` only for a file that is nothing else | The one function that reads the clock, the one test helper that sleeps, a declaration that reads or writes JSON whose shape it does not own |
| `includes` or `excludes` of whole source sets | The rule in `config/detekt.yml` | A rule for test sources alone, or for main sources alone |

- Test sources are `src/test`, `src/testFixtures`, `src/regressionTest` and `src/benchmarks`.
- A rule that is configured more than once is suppressed by its whole id: `@Suppress("ForbiddenMethodCall/clock")` or `@Suppress("ForbiddenMethodCall/sleep")`. detekt does not honor `ForbiddenMethodCall` alone for either.
- `NoRawJson` reports each use of a tree type and not its import, so that a mark on one declaration leaves the rest of the file checked.
- Tests wait for another thread or process with `await` from `harness-api`'s test fixtures, which is the one helper that sleeps.

### What detekt does not see

detekt at this version analyzes without a module's compiler plugins. In a module that uses the Kotlin serialization plugin, a call to a generated `serializer()` is an unresolved reference to it, and its task prints that compiler errors were found during analysis. The rules above look at syntax, or resolve calls to the JDK and to kotlinx coroutines, so none of them reads those expressions.
