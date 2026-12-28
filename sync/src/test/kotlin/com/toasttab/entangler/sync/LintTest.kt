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

package com.toasttab.entangler.sync

import com.android.build.gradle.internal.lint.AndroidLintAnalysisTask
import com.android.build.gradle.internal.lint.AndroidLintCopyReportTask
import com.android.build.gradle.internal.lint.AndroidLintGlobalTask
import com.android.build.gradle.internal.lint.AndroidLintTask
import com.android.build.gradle.internal.lint.AndroidLintTextOutputTask
import com.android.build.gradle.internal.lint.LintModelWriterTask
import com.google.common.truth.Truth.assertThat
import org.gradle.api.Project
import org.gradle.api.artifacts.transform.InputArtifact
import org.gradle.api.artifacts.transform.TransformAction
import org.gradle.api.artifacts.transform.TransformOutputs
import org.gradle.api.artifacts.transform.TransformParameters
import org.gradle.api.attributes.Attribute
import org.gradle.api.attributes.Usage
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.provider.Provider
import org.junit.jupiter.api.Test
import java.nio.file.Files

internal class Android(
    val lint: LintSettings
)

internal abstract class ShippedChecks : TransformAction<TransformParameters.None> {
    @get:InputArtifact
    abstract val library: Provider<FileSystemLocation>

    override fun transform(outputs: TransformOutputs) {
        outputs.file(library.get().asFile)
    }
}

internal class LintSettings(
    val lintConfig: Any?,
    val baseline: Any?,
    val checkDependencies: Boolean = false
)

private fun androidLint(project: Project, usual: String = "Release") {
    val tasks = project.tasks
    for (variant in listOf("Release", "Debug")) {
        tasks.register("lint$variant", AndroidLintTask::class.java)
        tasks.register("lintReport$variant", AndroidLintTask::class.java)
        tasks.register("lintAnalyze$variant", AndroidLintAnalysisTask::class.java) {
            it.lintModelDirectory.set(project.layout.buildDirectory.dir("intermediates/lint_model/$variant"))
        }
        tasks.register("generate${variant}LintModel", LintModelWriterTask::class.java) {
            it.outputDirectory.set(project.layout.buildDirectory.dir("intermediates/lint_model/$variant"))
        }
        tasks.register("lintFix$variant", AndroidLintTask::class.java)
        tasks.register("updateLintBaseline$variant", AndroidLintTask::class.java)
        tasks.register("lintVital$variant", AndroidLintTask::class.java)
        tasks.register("copy${variant}LintReports", AndroidLintCopyReportTask::class.java)
    }
    tasks.register("generateBrokenLintModel", LintModelWriterTask::class.java)
    tasks.register("lintTextDebug", AndroidLintTextOutputTask::class.java)
    tasks.register("lint", AndroidLintGlobalTask::class.java) { it.dependsOn("lint$usual") }
}

private val FOLLOWED =
    mapOf(
        "lintRelease" to listOf("Release"),
        "lintReportRelease" to listOf("Release"),
        "lintAnalyzeRelease" to listOf("Release"),
        "lintDebug" to listOf("Debug"),
        "lintReportDebug" to listOf("Debug"),
        "lintAnalyzeDebug" to listOf("Debug"),
        "lintTextDebug" to listOf("Debug"),
        "lint" to listOf("Release")
    )

private const val POM =
    """<project><modelVersion>4.0.0</modelVersion><groupId>lib</groupId><artifactId>added</artifactId><version>1</version></project>"""

class LintTest {
    private val checkout = Checkout()
    private val project = checkout.project

    @Test
    fun `reports lint version, settings, checks and model paths with the default variant first`() {
        androidLint(project)
        project.extensions.add("android", Android(LintSettings(project.file("lint.xml"), project.file("lint-baseline.xml"))))
        project.configurations.create("lintChecks")
        project.dependencies.add("lintChecks", project.files("build-logic/lint-checks/build/libs/lint-checks.jar"))

        val reported = checkout.reported().at("lint")

        assertThat(reported.getValue("groovy") as List<*>).isNotEmpty()
        assertThat((reported.getValue("groovy") as List<*>).all { java.io.File(it.toString()).isFile }).isTrue()
        assertThat(reported - "groovy").isEqualTo(
            mapOf(
                "agp" to "9.5.1",
                "version" to null,
                "checks" to listOf("build-logic/lint-checks/build/libs/lint-checks.jar"),
                "config" to "lint.xml",
                "baseline" to "lint-baseline.xml",
                "dependencies" to false,
                "models" to listOf("build/intermediates/lint_model/Release", "build/intermediates/lint_model/Debug"),
                "libraries" to null,
                "apart" to null,
                "classpath" to emptyList<String>(),
                "variants" to FOLLOWED
            )
        )
    }

    @Test
    fun `uses the lint jars from the first task that runs lint`() {
        androidLint(project)
        val fetched = Files.createTempDirectory("fetched").toRealPath().resolve("lint-gradle-32.5.1.jar").toFile()
        project.tasks.named("lintAnalyzeDebug", AndroidLintAnalysisTask::class.java) { it.lintTool.classpath.from(fetched) }
        project.tasks.named("lintRelease", AndroidLintTask::class.java) { it.lintTool.classpath.from(project.file("other.jar")) }

        assertThat(checkout.reported().at("lint")["classpath"]).isEqualTo(listOf(fetched.path))
    }

    @Test
    fun `uses the plugin's lint configuration to resolve jars when no task runs lint`() {
        project.tasks.register("generateDebugLintModel", LintModelWriterTask::class.java) {
            it.outputDirectory.set(project.layout.buildDirectory.dir("lint/Debug"))
        }
        val fetched = Files.createTempDirectory("fetched").toRealPath().resolve("lint-gradle-32.5.1.jar").toFile()
        project.configurations.create("androidLintTool")
        project.dependencies.add("androidLintTool", project.files(fetched))

        assertThat(checkout.reported().at("lint")["classpath"]).isEqualTo(listOf(fetched.path))
    }

    @Test
    fun `reports Gradle's jar resolution error alongside the rest of the lint settings`() {
        androidLint(project)
        project.tasks.named("lintAnalyzeDebug", AndroidLintAnalysisTask::class.java) {
            it.lintTool.classpath.from(project.provider<Any> { error("Could not find com.android.tools.lint:lint-gradle:32.5.1.") })
        }

        val lint = checkout.reported().at("lint")

        assertThat(lint["unable"] as String).endsWith("Could not find com.android.tools.lint:lint-gradle:32.5.1.")
        assertThat(lint["classpath"]).isNull()
        assertThat(lint["agp"]).isEqualTo("9.5.1")
    }

    @Test
    fun `reports the project that provides the test fixtures the sources use`() {
        androidLint(project)
        val lender = checkout.child("lender")
        lender.pluginManager.apply("java-library")
        lender.pluginManager.apply("java-test-fixtures")
        project.configurations.create("compileClasspath")
        val tests = project.configurations.create("testCompileClasspath")
        tests.attributes.attribute(Usage.USAGE_ATTRIBUTE, project.objects.named(Usage::class.java, Usage.JAVA_API))
        project.dependencies.add("testCompileClasspath", project.dependencies.testFixtures(lender))
        val model = checkout.file("build/intermediates/lint_model/Release/module.xml")
        checkout.file("build.gradle").setLastModified(model.lastModified() + 2_000)

        val libraries = checkout.reported().at("lint")["libraries"]

        assertThat(libraries).isEqualTo(mapOf("main" to emptyList<String>(), "test" to listOf("project::lender", "fixtures::lender")))
    }

    @Test
    fun `reports current compile libraries only for build scripts newer than the lint model`() {
        androidLint(project)
        val repository = checkout.file("repository/lib/added/1/added-1.jar").parentFile
        checkout.file("repository/lib/added/1/added-1.pom", POM)
        project.repositories.maven { it.url = checkout.file("repository/marker").parentFile.toURI() }
        project.configurations.create("compileClasspath")
        project.configurations.create("testCompileClasspath").extendsFrom(project.configurations.getByName("compileClasspath"))
        project.dependencies.add("compileClasspath", "lib:added:1")
        project.dependencies.add("compileClasspath", project.files("local.jar"))
        val beside = checkout.child("beside").also { it.configurations.create("default") }
        project.dependencies.add("compileClasspath", beside)
        val model = checkout.file("build/intermediates/lint_model/Release/module.xml")
        val script = checkout.file("build.gradle")
        val jar = java.io.File(repository, "added-1.jar").path

        script.setLastModified(model.lastModified() + 2_000)
        val after = checkout.reported().at("lint")["libraries"]
        script.setLastModified(model.lastModified() - 2_000)
        val before = checkout.reported().at("lint")["libraries"]

        assertThat(after).isEqualTo(mapOf("main" to listOf("project::beside", jar), "test" to listOf("project::beside", jar)))
        assertThat(before).isNull()
    }

    @Test
    fun `reports compile dependencies for sources without a lint model`() {
        androidLint(project)
        project.extensions.add("android", Android(LintSettings(null, null)))
        project.configurations.create("debugScreenshotTestCompileClasspath")
        project.dependencies.add("debugScreenshotTestCompileClasspath", checkout.child("beside").also { it.configurations.create("default") })
        checkout.file("src/screenshotTestDebug/kotlin/Shot.kt")

        assertThat(checkout.reported().at("lint")["libraries"]).isEqualTo(mapOf("screenshotTest" to listOf("project::beside")))
    }

    @Test
    fun `reports what each source set type compiles against when a variant has a classpath for it`() {
        androidLint(project)
        project.tasks.register("lintAnalyzeDebugAndroidTest", AndroidLintAnalysisTask::class.java) {
            it.lintModelDirectory.set(project.layout.buildDirectory.dir("intermediates/android_test_lint_model/Debug"))
        }
        project.extensions.add("android", Android(LintSettings(null, null)))
        listOf("ScreenshotTest", "AndroidTest", "UnitTest", "Benchmark").forEach { project.configurations.create("debug${it}CompileClasspath") }
        checkout.file("src/screenshotTestDebug/kotlin/Shot.kt")
        checkout.file("src/androidTest/kotlin/OnDevice.kt")
        checkout.file("src/main/kotlin/A.kt")
        checkout.file("src/test/kotlin/ATest.kt")

        val libraries = checkout.reported().at("lint")["libraries"] as Map<*, *>

        assertThat(libraries.keys).containsExactly("androidTest", "screenshotTest")
    }

    @Test
    fun `reports lint checks bundled in Android libraries alongside compile dependencies`() {
        androidLint(project)
        project.extensions.add("android", Android(LintSettings(null, null)))
        val jar = checkout.file("repository/lib/added/1/added-1.jar").path
        checkout.file("repository/lib/added/1/added-1.pom", POM)
        project.repositories.maven { it.url = checkout.file("repository/marker").parentFile.toURI() }
        val type = Attribute.of("artifactType", String::class.java)
        project.dependencies.registerTransform(ShippedChecks::class.java) {
            it.from.attribute(type, "jar")
            it.to.attribute(type, "android-lint")
        }
        project.configurations.create("debugScreenshotTestCompileClasspath")
        project.dependencies.add("debugScreenshotTestCompileClasspath", "lib:added:1")
        checkout.file("src/screenshotTestDebug/kotlin/Shot.kt")

        assertThat(checkout.reported().at("lint")["libraries"]).isEqualTo(mapOf("screenshotTest" to listOf("lint:$jar")))
    }

    private fun variants(suffix: String = "CompileClasspath") {
        androidLint(project, usual = "Debug")
        project.tasks.register("lintAnalyzeDebugUnitTest", AndroidLintAnalysisTask::class.java)
        project.extensions.add("android", Android(LintSettings(null, null)))
        checkout.file("repository/lib/added/1/added-1.jar")
        checkout.file("repository/lib/added/1/added-1.pom", POM)
        project.repositories.maven { it.url = checkout.file("repository/marker").parentFile.toURI() }
        val type = Attribute.of("artifactType", String::class.java)
        project.dependencies.registerTransform(ShippedChecks::class.java) {
            it.from.attribute(type, "jar")
            it.to.attribute(type, "android-classes-jar")
        }
        val shared = project.configurations.create("implementation")
        for (variant in listOf("debug", "release")) {
            project.configurations.create("$variant$suffix").extendsFrom(shared, project.configurations.create("${variant}Implementation"))
        }
        project.dependencies.add("implementation", checkout.child("shared").also { it.configurations.create("default") })
    }

    @Test
    fun `reports compile dependencies unique to either the usual variant or another linted variant`() {
        variants()
        project.dependencies.add("debugImplementation", "lib:added:1")
        project.dependencies.add("debugImplementation", checkout.child("beside").also { it.configurations.create("default") })
        project.dependencies.add("releaseImplementation", checkout.child("quiet").also { it.configurations.create("default") })
        val jar = checkout.file("repository/lib/added/1/added-1.jar").path

        assertThat(checkout.reported().at("lint")["apart"]).isEqualTo(
            mapOf(
                "from" to "debug",
                "main" to
                    mapOf("Release" to mapOf("lacks" to listOf("library:lib:added", "project::beside", jar), "has" to listOf("project::quiet")))
            )
        )
    }

    @Test
    fun `reports unit test classpath differences just like main sources`() {
        variants("UnitTestCompileClasspath")
        project.configurations.create("debugCompileClasspath")
        project.dependencies.add("debugImplementation", checkout.child("beside").also { it.configurations.create("default") })

        assertThat(checkout.reported().at("lint")["apart"]).isEqualTo(
            mapOf("from" to "debug", "test" to mapOf("Release" to mapOf("lacks" to listOf("project::beside"), "has" to emptyList<String>())))
        )
    }

    @Test
    fun `skips variants with identical declarations or resolved dependencies`() {
        variants()
        val alike = checkout.reported().at("lint")["apart"]
        project.dependencies.add("debugImplementation", checkout.child("shared"))
        val same = checkout.reported().at("lint")["apart"]

        assertThat(alike).isNull()
        assertThat(same).isNull()
    }

    @Test
    fun `skips variants Gradle cannot fully resolve`() {
        variants()
        project.dependencies.add("debugImplementation", checkout.child("beside").also { it.configurations.create("default") })
        project.dependencies.add("debugImplementation", "lib:missing:1")

        assertThat(checkout.reported().at("lint")["apart"]).isNull()
    }

    @Test
    fun `non-Android projects have no variant differences`() {
        androidLint(project, usual = "Debug")
        project.configurations.create("debugCompileClasspath").extendsFrom(project.configurations.create("debugImplementation"))
        project.configurations.create("releaseCompileClasspath")
        project.dependencies.add("debugImplementation", checkout.child("beside").also { it.configurations.create("default") })

        assertThat(checkout.reported().at("lint")["apart"]).isNull()
    }

    @Test
    fun `distinguishes lint checks from fixes, vital tasks and tasks that only move reports`() {
        androidLint(project)

        assertThat(checkout.reported().at("tasks").filterValues { it == listOf("lint") }.keys).containsExactly(
            "lint",
            "lintDebug",
            "lintRelease",
            "lintReportDebug",
            "lintReportRelease",
            "lintAnalyzeDebug",
            "lintAnalyzeRelease",
            "lintTextDebug"
        )
    }

    @Test
    fun `reports a lint-only task with the variants it checks`() {
        androidLint(project)
        project.tasks.register("lintAll") { it.dependsOn("lintDebug", "lintReportRelease") }
        project.tasks.register("verify") { it.dependsOn("lintAll") }

        val variants = checkout.reported().at("lint")["variants"] as Map<*, *>

        assertThat(variants).containsAtLeastEntriesIn(FOLLOWED)
        assertThat(variants["lintAll"] as List<*>).containsExactly("Debug", "Release")
        assertThat(variants["verify"] as List<*>).containsExactly("Debug", "Release")
    }

    @Test
    fun `reads non-Android settings from the lint extension and reports none if both extensions are absent`() {
        androidLint(project)
        project.extensions.add("lint", LintSettings(null, project.file("baseline.xml")))
        val other = checkout.child("other")
        androidLint(other)
        other.extensions.add("android", "no lint settings here")

        val jvm = checkout.reported().at("lint")
        val bare = checkout.reported(other).at("lint")

        assertThat(jvm["config"]).isNull()
        assertThat(jvm["baseline"]).isEqualTo("baseline.xml")
        assertThat(bare["config"]).isNull()
        assertThat(bare["baseline"]).isNull()
        assertThat(bare["checks"]).isEqualTo(emptyList<String>())
    }

    @Test
    fun `reports whether lint also checks project dependencies`() {
        androidLint(project)
        project.extensions.add("android", Android(LintSettings(null, null, checkDependencies = true)))
        val other = checkout.child("other")
        androidLint(other)
        other.extensions.add("android", "no lint settings here")

        assertThat(checkout.reported().at("lint")["dependencies"]).isEqualTo(true)
        assertThat(checkout.reported(other).at("lint")["dependencies"]).isEqualTo(false)
    }

    @Test
    fun `ignores lint settings that aren't files`() {
        androidLint(project)
        project.extensions.add("android", Android(LintSettings("lint.xml", project.file("lint-baseline.xml"))))

        val lint = checkout.reported().at("lint")

        assertThat(lint["config"]).isNull()
        assertThat(lint["baseline"]).isEqualTo("lint-baseline.xml")
    }

    @Test
    fun `sorts models by task name when lint targets one variant and there's no default variant`() {
        project.tasks.register("lint", AndroidLintTask::class.java)
        for (variant in listOf("Release", "Debug")) {
            project.tasks.register("generate${variant}LintModel", LintModelWriterTask::class.java) {
                it.outputDirectory.set(project.layout.buildDirectory.dir("lint/$variant"))
            }
        }

        assertThat(checkout.reported().at("lint")["models"]).isEqualTo(listOf("build/lint/Debug", "build/lint/Release"))
    }

    @Test
    fun `omits lint when the Android Gradle plugin registers no lint task`() {
        assertThat(checkout.reported()["lint"]).isNull()
    }

    @Test
    fun `lists the default variant's jars first for dependent projects`() {
        androidLint(project)
        for ((variant, artifacts) in mapOf(
            "release" to listOf("android-classes-jar", "r-class-jar"),
            "debug" to listOf("android-classes-jar")
        )) {
            project.configurations.create("${variant}ApiElements") { elements ->
                elements.isCanBeResolved = false
                artifacts.forEach { type ->
                    elements.outgoing.artifact(project.file("build/$variant/$type.jar")) { it.type = type }
                }
                elements.outgoing.artifact(project.file("build/$variant/classes")) { it.type = "android-classes-directory" }
            }
        }
        project.configurations.create("debugTestFixturesApiElements") { elements ->
            elements.isCanBeResolved = false
            elements.outgoing.capability("fixture:fixture-test-fixtures:1")
            elements.outgoing.artifact(project.file("build/fixtures.jar")) { it.type = "android-classes-jar" }
        }
        project.configurations.create("resolvedApiElements") { it.outgoing.artifact(project.file("build/resolved.jar")) }

        assertThat(checkout.reported()["offers"]).isEqualTo(
            listOf(
                listOf("build/release/android-classes-jar.jar", "build/release/r-class-jar.jar"),
                listOf("build/debug/android-classes-jar.jar")
            )
        )
    }
}
