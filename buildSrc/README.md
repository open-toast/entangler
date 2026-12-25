# Build conventions

Every module gets its configuration from a convention plugin here, so a module's build script is little more than a plugin ID and its dependencies. The configuration cache and isolated projects are on. Nothing is published.

| Plugin | What it sets up |
|---|---|
| `entangler.kotlin` | Kotlin on JDK 27 for JVM 21, with warnings as errors, JUnit Jupiter and Truth for tests, and `entangler.lint` |
| `entangler.lint` | ktlint through Spotless for the module's Kotlin and Kotlin scripts: 145-character lines and no rule set beyond ktlint's own |
| `entangler.bridge` | `entangler.kotlin` and the dependency on `bridge-protocol` |
| `entangler.gradle-logic` | For code that runs inside another build's Gradle, which is the sync plugin: the Gradle API, JVM 17, Kotlin API 2.3, and a JaCoCo floor of 95% line coverage that fails `check` |
| `entangler.proto` | Kotlin generated from protobuf with protokt. buf lints the protobuf under a shared configuration and Spotless formats it with the same buf executable |
| `entangler.benchmarks` | A `benchmarks` source set run with kotlinx-benchmark (`./gradlew :worker:benchmark`) |
| `entangler.root` | Formatting for `buildSrc`, `bridge-shared` and the version catalog |

Tests use JUnit Jupiter and Truth. Run the test tasks you need by name, for example `./gradlew :worker:test :sync:test`: the installed hooks already check entangler's own Kotlin, scripts, protobuf and version catalog.
