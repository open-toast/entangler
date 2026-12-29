# Build conventions

Convention plugins configure the modules. The root build enables configuration cache and isolated projects. No module publishes artifacts.

| Plugin | Configuration |
|---|---|
| `entangler.kotlin` | JDK 27, JVM 21, warnings as errors, JUnit Jupiter, Truth, `entangler.lint` and a JaCoCo report of the lines the module's tests run |
| `entangler.serialization` | The Kotlin serialization compiler plugin, for a module with `@Serializable` classes |
| `entangler.lint` | Spotless with ktlint for sources under `src` and Kotlin scripts, a 145-character line limit, ktlint rules and the license header |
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
| `bin/entangle*`, `bench/*.sh`, the version catalog, `gradle.properties`, `regression/todo`'s `gradle.properties` and detekt configuration | [`gradle/license-header-hash-style`](../gradle/license-header-hash-style) | The first line that is not blank, after any `#!` line |

A file keeps the year its header has. The todo app's own Spotless does not ask for the header, so the outer build puts it on that app's files.

Run test tasks by name, for example `./gradlew :worker:test :sync:test`. Test JVM options and worker fixture arguments also reach mutation-test JVMs.

Kotlin modules expose an independent `mutate` task: `./gradlew :<module>:mutate`. It runs PIT at the [catalog version](../gradle/libs.versions.toml) with the module's tests and writes `build/reports/pitest`; `check` does not run it. There is no threshold or Kotlin filter, so reports include compiler-generated code. `analyzer-buf` has no tests to run.
