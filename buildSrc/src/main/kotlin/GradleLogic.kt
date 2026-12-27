import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.dependencies
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

/**
 * Compiles the project's Kotlin against the Gradle API for use in other builds. Targets the catalog's `gradle-jvm` JVM version
 * and limits Kotlin API calls to the catalog's `gradle-kotlin` version. The jar omits the Kotlin standard library because the
 * host Gradle supplies it.
 *
 * Opens `java.lang` in the test JVM so Gradle can define classes there when tests build projects in the same JVM.
 */
fun Project.gradleLogic() {
    bytecode(catalog.version("gradle-jvm"))

    configure<KotlinJvmProjectExtension> {
        compilerOptions {
            apiVersion.set(KotlinVersion.fromVersion(catalog.version("gradle-kotlin")))
        }
    }

    dependencies {
        "compileOnly"(gradleApi())

        "testImplementation"(gradleApi())
    }

    testJvm("--add-opens=java.base/java.lang=ALL-UNNAMED")
}
