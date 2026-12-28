# Build conventions

Convention plugins configure the modules. The root build enables configuration cache and isolated projects. No module publishes artifacts.

| Plugin | Configuration |
|---|---|
| `entangler.kotlin` | JDK 27, JVM 21, warnings as errors, JUnit Jupiter, Truth and `entangler.lint` |
| `entangler.lint` | Spotless with ktlint for sources under `src` and Kotlin scripts, a 145-character line limit and ktlint rules |
| `entangler.program` | `entangler.kotlin`, the `application` plugin with native access enabled, `worker-client` and Clikt; the module names its main class |
| `entangler.analyzer` | `entangler.kotlin`, `analyzer-api` and its signature checks for tests |
| `entangler.tool-half` | `entangler.kotlin` for a project nested in an analyzer module: a jar named after both, compiled against that module without packaging it |
| `entangler.gradle-logic` | `entangler.kotlin`, Gradle API, JVM 17, Kotlin API 2.3 and a 95% JaCoCo line-coverage floor enforced by `check` |
| `entangler.benchmarks` | A `benchmarks` source set with kotlinx-benchmark, run as `./gradlew :worker:benchmark` |
| `entangler.root` | Formatting for root scripts, `buildSrc`, `tool-shared` and the version catalog |

Run test tasks by name, for example `./gradlew :worker:test :sync:test`. Test JVM options and worker fixture arguments also reach mutation-test JVMs.

Kotlin modules expose an independent `mutate` task: `./gradlew :<module>:mutate`. It runs PIT at the [catalog version](../gradle/libs.versions.toml) with the module's tests and writes `build/reports/pitest`; `check` does not run it. There is no threshold or Kotlin filter, so reports include compiler-generated code. `analyzer-buf` has no tests to run.
