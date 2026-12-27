import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.dependencies
import org.gradle.kotlin.dsl.withType
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

/**
 * Configures Kotlin compilation with the catalog's `java-toolchain` JDK and `java-target` JVM target. Treats warnings as
 * errors and configures tests to use JUnit Jupiter and Truth on the JUnit Platform.
 */
fun Project.kotlinModule() {
    pluginManager.apply("org.jetbrains.kotlin.jvm")

    configure<KotlinJvmProjectExtension> {
        jvmToolchain(catalog.version("java-toolchain").toInt())
        compilerOptions {
            allWarningsAsErrors.set(true)
        }
    }
    bytecode(catalog.version("java-target"))

    dependencies {
        "testImplementation"(catalog.library("junit-jupiter"))
        "testImplementation"(catalog.library("truth"))

        "testRuntimeOnly"(catalog.library("junit-platformLauncher"))
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        if (!utf8Locale()) {
            environment("LC_ALL", "C.UTF-8")
        }
    }
    mutation()
    testJvm("--sun-misc-unsafe-memory-access=allow", "--enable-native-access=ALL-UNNAMED", "--enable-final-field-mutation=ALL-UNNAMED")
}

private fun Project.utf8Locale(): Boolean =
    listOf("LC_ALL", "LC_CTYPE", "LANG").firstNotNullOfOrNull { providers.environmentVariable(it).orNull?.takeIf(String::isNotEmpty) }
        ?.contains(Regex("utf-?8", RegexOption.IGNORE_CASE)) == true

internal fun Project.bytecode(version: String) {
    configure<KotlinJvmProjectExtension> {
        compilerOptions {
            jvmTarget.set(JvmTarget.fromTarget(version))
        }
    }

    tasks.withType<JavaCompile>().configureEach {
        options.release.set(version.toInt())
    }
}

/** Compiles the main Kotlin sources in [directory] alongside the project's own sources. The path is relative to the build root. */
fun Project.sharedSources(directory: String) {
    configure<KotlinJvmProjectExtension> {
        sourceSets.named("main") {
            kotlin.srcDir(layout.settingsDirectory.dir("$directory/src/main/kotlin"))
        }
    }
}

/** Gives the Kotlin compiler access to internal declarations in jars on [classpath] whose names start with [prefix]. */
fun Project.friendOf(classpath: Configuration, prefix: String) {
    configure<KotlinJvmProjectExtension> {
        compilerOptions {
            freeCompilerArgs.addAll(
                classpath.elements.map { jars ->
                    listOf("-Xfriend-paths=" + jars.map { it.asFile }.filter { it.name.startsWith(prefix) }.joinToString(",") { it.path })
                }
            )
        }
    }
}
