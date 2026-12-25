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

    val bytecode = catalog.version("java-target")

    configure<KotlinJvmProjectExtension> {
        jvmToolchain(catalog.version("java-toolchain").toInt())
        compilerOptions {
            jvmTarget.set(JvmTarget.fromTarget(bytecode))
            allWarningsAsErrors.set(true)
        }
    }

    tasks.withType<JavaCompile>().configureEach {
        options.release.set(bytecode.toInt())
    }

    dependencies {
        "testImplementation"(catalog.library("junit-jupiter"))
        "testImplementation"(catalog.library("truth"))

        "testRuntimeOnly"(catalog.library("junit-platformLauncher"))
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        jvmArgs("--sun-misc-unsafe-memory-access=allow", "--enable-native-access=ALL-UNNAMED", "--enable-final-field-mutation=ALL-UNNAMED")
    }
}

/** Compiles the main Kotlin sources in each of the [directories] alongside the project's own sources. Paths are relative to the build root. */
fun Project.sharedSources(vararg directories: String) {
    configure<KotlinJvmProjectExtension> {
        sourceSets.named("main") {
            directories.forEach { kotlin.srcDir(layout.settingsDirectory.dir("$it/src/main/kotlin")) }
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
