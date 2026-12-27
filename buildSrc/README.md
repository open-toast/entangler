# Build conventions

Convention plugins configure the modules. Configuration cache and isolated projects are enabled; nothing is published.

| Plugin | Configuration |
|---|---|
| `entangler.kotlin` | JDK 27, JVM 21, warnings as errors, JUnit Jupiter, Truth and `entangler.lint` |
| `entangler.lint` | Spotless with ktlint for sources under `src` and Kotlin scripts, 145-character lines and ktlint's own rules |
| `entangler.program` | `entangler.kotlin`, the `application` plugin with native access enabled, `worker-client` and Clikt; the module names its main class |
| `entangler.bridge` | `entangler.kotlin` and `bridge-protocol` |
| `entangler.gradle-logic` | `entangler.kotlin`, Gradle API, JVM 17, Kotlin API 2.3 and a 95% JaCoCo line-coverage floor enforced by `check` |
| `entangler.benchmarks` | A `benchmarks` source set with kotlinx-benchmark, run as `./gradlew :worker:benchmark` |
| `entangler.root` | Formatting for root scripts, `buildSrc`, `bridge-shared` and the version catalog |

Run test tasks by name, for example `./gradlew :worker:test :sync:test`. Test JVM options and worker fixture arguments also reach mutation-test JVMs.

Every Kotlin module has an independent `mutate` task: `./gradlew :<module>:mutate`. It runs PIT 1.31.1 with the module's tests and writes `build/reports/pitest`; `check` does not run it. There is no threshold or Kotlin filter, so reports include compiler-generated code. `bridge-lint` has no tests to run.
