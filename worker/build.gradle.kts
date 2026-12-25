import org.gradle.process.ExecOperations
import java.io.ByteArrayOutputStream
import javax.inject.Inject

plugins {
    alias(libs.plugins.kotlin.allopen)
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlinx.benchmark)
    alias(libs.plugins.protokt)
}

val bridges by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}

val syncPlugins by configurations.creating {
    isCanBeConsumed = false
}

val ktlintFixture by configurations.creating {
    isCanBeConsumed = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
        attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
        attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, objects.named(TargetJvmEnvironment.STANDARD_JVM))
    }
}

sourceSets {
    create("benchmarks")
}

kotlin {
    sourceSets.main {
        kotlin.srcDir(rootProject.file("bridge-protocol/src/main/kotlin"))
    }
    target {
        compilations.getByName("benchmarks").associateWith(compilations.getByName("main"))
    }
}

allOpen {
    annotation("org.openjdk.jmh.annotations.State")
}

protokt {
    generate {
        lite()
    }
}

benchmark {
    targets {
        register("benchmarks")
    }
    configurations {
        named("main") {
            warmups = 3
            iterations = 5
            iterationTime = 2
            iterationTimeUnit = "s"
            mode = "avgt"
            outputTimeUnit = "us"
            advanced("jvmForks", 1)
            findProperty("benchmarkInclude")?.toString()?.let { include(it) }
        }
    }
}

dependencies {
    implementation(libs.caffeine)
    implementation(libs.hdrhistogram)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.sqlite.jdbc)
    implementation(libs.tomlj)

    runtimeOnly(libs.slf4j.nop)

    testImplementation(gradleTestKit())
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.truth)

    testRuntimeOnly(libs.junit.platformLauncher)

    syncPlugins(libs.detekt.gradlePlugin)
    syncPlugins(libs.kotlin.gradlePlugin)
    syncPlugins(libs.spotless.gradlePlugin)

    "benchmarksImplementation"(libs.kotlinx.benchmark.runtime)

    ktlintFixture(libs.ktlint.cli)

    bridges(libs.kotlin.stdlib)
    bridges(libs.slf4j.api)
    bridges(libs.slf4j.nop)
    bridges(project(":bridge-detekt"))
    bridges(project(":bridge-lint"))
    bridges(project(":bridge-spotless"))
}

tasks.test {
    val syncScript = rootProject.layout.projectDirectory.file("sync/model.init.gradle")
    val pluginJars: FileCollection = syncPlugins
    val bridgeJars: FileCollection = bridges
    val ktlintJars: FileCollection = ktlintFixture
    val ktlint = libs.versions.ktlint.get()
    inputs.file(syncScript).withPropertyName("syncScript").withPathSensitivity(PathSensitivity.NONE)
    inputs.files(pluginJars).withPropertyName("syncPlugins").withNormalizer(ClasspathNormalizer::class)
    inputs.files(bridgeJars).withPropertyName("bridges").withNormalizer(ClasspathNormalizer::class)
    inputs.files(ktlintJars).withPropertyName("ktlintFixture").withNormalizer(ClasspathNormalizer::class)
    inputs.property("ktlint", ktlint)
    useJUnitPlatform()
    jvmArgs("--sun-misc-unsafe-memory-access=allow", "--enable-native-access=ALL-UNNAMED", "--enable-final-field-mutation=ALL-UNNAMED")
    jvmArgumentProviders.add(
        CommandLineArgumentProvider {
            listOf(
                "-Dentangler.syncScript=${syncScript.asFile}",
                "-Dentangler.syncPlugins=${pluginJars.asPath}",
                "-Dentangler.bridges=${bridgeJars.asPath}",
                "-Dentangler.ktlintJars=${ktlintJars.asPath}",
                "-Dentangler.ktlint=$ktlint",
            )
        }
    )
}

/** A value source for the checkout's current commit, or an empty string if Git or its metadata is missing. */
abstract class HeadCommit : ValueSource<String, HeadCommit.Parameters> {
    interface Parameters : ValueSourceParameters {
        val checkout: DirectoryProperty
    }

    @get:Inject
    abstract val exec: ExecOperations

    override fun obtain(): String =
        try {
            val output = ByteArrayOutputStream()
            val result =
                exec.exec {
                    commandLine("git", "-C", parameters.checkout.get().asFile.path, "rev-parse", "HEAD")
                    standardOutput = output
                    errorOutput = ByteArrayOutputStream()
                    isIgnoreExitValue = true
                }
            if (result.exitValue == 0) output.toString().trim() else ""
        } catch (_: Exception) {
            ""
        }
}

val stampCommit by tasks.registering {
    val commit = providers.of(HeadCommit::class) { parameters.checkout.set(rootProject.layout.projectDirectory) }
    val stamp = layout.buildDirectory.file("stamp/commit")
    inputs.property("commit", commit)
    outputs.file(stamp)
    doLast {
        stamp.get().asFile.writeText(commit.get() + "\n")
    }
}

tasks.register<Sync>("dist") {
    group = "distribution"
    description = "Assembles the worker and its analyzer bridges under the root build/dist directory."
    into(rootProject.layout.buildDirectory.dir("dist"))
    from(stampCommit)
    into("lib") {
        from(configurations.runtimeClasspath)
        from(tasks.jar)
    }
    into("bridges") {
        from(bridges)
    }
}
