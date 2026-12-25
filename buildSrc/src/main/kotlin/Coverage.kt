import org.gradle.api.Project
import org.gradle.kotlin.dsl.named
import org.gradle.testing.jacoco.tasks.JacocoCoverageVerification
import org.gradle.testing.jacoco.tasks.JacocoReport

/**
 * Configures JaCoCo to report line coverage for the project's main sources in `build/reports/jacoco` after each test
 * run. Fails `check` if the project's tests cover less than the fraction specified by [minimum], such as `0.9`.
 */
fun Project.coverage(minimum: String) {
    pluginManager.apply("jacoco")

    tasks.named("test") {
        finalizedBy("jacocoTestReport")
    }

    tasks.named<JacocoReport>("jacocoTestReport") {
        dependsOn("test")
        reports {
            xml.required.set(true)
        }
    }

    tasks.named<JacocoCoverageVerification>("jacocoTestCoverageVerification") {
        dependsOn("test")
        violationRules {
            rule {
                limit {
                    counter = "LINE"
                    this.minimum = minimum.toBigDecimal()
                }
            }
        }
    }

    tasks.named("check") {
        dependsOn("jacocoTestCoverageVerification")
    }
}
