/*
 * Copyright (c) 2026 Toast, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.testing.Test
import org.gradle.jvm.toolchain.JavaLauncher
import org.gradle.jvm.toolchain.JavaToolchainService
import org.gradle.kotlin.dsl.dependencies
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.register
import org.gradle.kotlin.dsl.withType
import org.gradle.process.CommandLineArgumentProvider
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import javax.inject.Inject

internal fun Project.mutation() {
    val pitest = toolClasspath("pitest")
    val sources = extensions.getByType<SourceSetContainer>()
    val toolchain = extensions.getByType<JavaToolchainService>().launcherFor(extensions.getByType<JavaPluginExtension>().toolchain)

    dependencies {
        "pitest"(catalog.library("pitest-commandLine"))
        "pitest"(catalog.library("pitest-junit5"))
    }

    val of = providers.gradleProperty("mutate.of").orNull
    val theirs =
        configurations.named("testRuntimeClasspath").flatMap { classpath ->
            classpath.incoming.artifacts.resolvedArtifacts.map { artifacts ->
                artifacts.filter { (it.id.componentIdentifier as? ProjectComponentIdentifier)?.projectPath == of }.map { it.file }
            }
        }

    tasks.register<Mutate>("mutate") {
        group = "verification"
        description = "Reports the changes PIT makes to the main code that no test catches."
        this.pitest.from(pitest)
        classpath.from(sources.named("test").map { it.runtimeClasspath })
        if (of == null) {
            mutable.from(sources.named("main").map { it.output.classesDirs })
            this.sources.from(sources.named("main").map { it.allSource.sourceDirectories })
            report.set(layout.buildDirectory.dir("reports/pitest"))
        } else {
            val directory = of.removePrefix(":").replace(':', '/')
            mutable.from(theirs)
            this.sources.from(isolated.rootProject.projectDirectory.dir("$directory/src/main/kotlin"))
            report.set(layout.buildDirectory.dir("reports/pitest-${directory.replace('/', '-')}"))
        }
        launcher.set(toolchain)
        threads.set(
            providers
                .gradleProperty("mutate.threads")
                .map { it.toInt() }
                .orElse((Runtime.getRuntime().availableProcessors() / 2).coerceAtLeast(1))
        )
        targetClasses.set(providers.gradleProperty("mutate.classes").map { it.split(',') }.orElse(listOf("com.toasttab.entangler.*")))
    }
}

internal fun Project.testJvm(vararg arguments: String) {
    tasks.withType<Test>().configureEach {
        jvmArgs(*arguments)
    }
    tasks.withType<Mutate>().configureEach {
        jvmArgs.addAll(*arguments)
    }
}

/** A Gradle task that runs PIT on a project's main code using that project's tests. */
@DisableCachingByDefault(because = "The arguments its tests' JVMs start with name files by where they are on this machine")
abstract class Mutate
@Inject
constructor(
    private val exec: ExecOperations
) : DefaultTask() {
    /** PIT and its JUnit plugin. */
    @get:Classpath
    abstract val pitest: ConfigurableFileCollection

    /**
     * The test runtime classpath. The task prepends the compiled main classes because test fixtures put the project's jar on
     * the classpath instead.
     */
    @get:Classpath
    abstract val classpath: ConfigurableFileCollection

    /** The compiled main code to mutate, either class directories or another project's jar. */
    @get:Classpath
    abstract val mutable: ConfigurableFileCollection

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    /** Arguments passed to each test JVM. */
    @get:Input
    abstract val jvmArgs: ListProperty<String>

    /** Providers of additional arguments for each test JVM. Callers must declare each provider's inputs as inputs to this task. */
    @get:Internal
    val jvmArgumentProviders = mutableListOf<CommandLineArgumentProvider>()

    /**
     * The number of JVMs that run tests in parallel. Defaults to half the available processors, rounded down to a
     * minimum of one, unless set with the Gradle property `mutate.threads`.
     */
    @get:Input
    abstract val threads: Property<Int>

    /**
     * PIT glob patterns for the classes to mutate. The Gradle property `mutate.classes` supplies a comma-separated list and
     * defaults to all classes in the project.
     */
    @get:Input
    abstract val targetClasses: ListProperty<String>

    @get:Nested
    abstract val launcher: Property<JavaLauncher>

    @get:OutputDirectory
    abstract val report: DirectoryProperty

    @TaskAction
    fun mutate() {
        val entries = temporaryDir.resolve("classpath")
        entries.writeText((mutable.files + classpath.files).joinToString("\n") { it.path })
        val java = launcher.get().executablePath.asFile.path
        val tool = pitest
        val arguments =
            listOf(
                "--reportDir", report.get().asFile.path,
                "--targetClasses", targetClasses.get().joinToString(","),
                "--targetTests", "com.toasttab.entangler.*",
                "--sourceDirs", sources.files.joinToString(",") { it.path },
                "--classPathFile", entries.path,
                "--mutableCodePaths", mutable.files.joinToString(",") { it.path },
                "--jvmArgs", (jvmArgs.get() + jvmArgumentProviders.flatMap { it.asArguments() }).joinToString(","),
                "--threads", threads.get().toString(),
                "--excludedClasses", GENERATED_CLASSES.joinToString(","),
                "--outputFormats", "XML,HTML",
                "--timestampedReports=false",
            )
        exec.javaexec {
            executable = java
            classpath = tool
            mainClass.set("org.pitest.mutationtest.commandline.MutationCoverageReport")
            args(arguments)
        }
    }
}

private val GENERATED_CLASSES = listOf("*\$\$serializer", "*\$DefaultImpls")
