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
import com.android.build.gradle.internal.lint.AndroidLintTask
import com.android.build.gradle.internal.lint.LintModelWriterTask
import com.android.build.gradle.internal.res.GenerateLibraryRFileTask
import com.android.build.gradle.internal.res.LinkApplicationAndroidResourcesTask
import com.google.common.truth.Truth.assertThat
import org.gradle.api.attributes.Attribute
import org.gradle.api.attributes.Usage
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path

class CompilationTest(
    @TempDir temporary: Path
) {
    private val checkout = Checkout(temporary)
    private val project = checkout.project

    @Test
    fun `lists lint model paths with the default variant first`() {
        androidLint(project)

        assertThat(checkout.reported().at("compile")).isEqualTo(
            mapOf(
                "models" to listOf("build/intermediates/lint_model/Release", "build/intermediates/lint_model/Debug"),
                "writers" to listOf("generateReleaseLintModel", "generateDebugLintModel"),
                "libraries" to null,
                "apart" to null,
                "resources" to null
            )
        )
    }

    @Test
    fun `indexes resource generation tasks by output jar and records the variant and transitivity`() {
        androidLint(project)
        project.tasks.register("generateDebugRFile", GenerateLibraryRFileTask::class.java) {
            it.rClassOutputJar.set(project.layout.buildDirectory.file("r/debug/R.jar"))
            it.nonTransitiveRClass.set(true)
            it.variantName = "debug"
        }
        project.tasks.register("generateReleaseRFile", GenerateLibraryRFileTask::class.java) {
            it.rClassOutputJar.set(project.layout.buildDirectory.file("r/release/R.jar"))
            it.nonTransitiveRClass.set(false)
            it.variantName = "release"
        }
        project.tasks.register("processDebugResources", LinkApplicationAndroidResourcesTask::class.java) {
            it.rClassOutputJar.set(project.layout.buildDirectory.file("linked/debug/R.jar"))
            it.variantName = "debug"
        }
        project.tasks.register("processReleaseResources", LinkApplicationAndroidResourcesTask::class.java) { it.variantName = "release" }
        project.tasks.register("generateBrokenRFile", GenerateLibraryRFileTask::class.java) {
            it.rClassOutputJar.set(project.layout.buildDirectory.file("r/broken/R.jar"))
        }

        assertThat(checkout.reported().at("compile")["resources"]).isEqualTo(
            mapOf(
                "build/r/debug/R.jar" to mapOf("task" to "generateDebugRFile", "variant" to "debug", "transitive" to false),
                "build/r/release/R.jar" to mapOf("task" to "generateReleaseRFile", "variant" to "release", "transitive" to true),
                "build/linked/debug/R.jar" to mapOf("task" to "processDebugResources", "variant" to "debug", "transitive" to false)
            )
        )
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

        val libraries = checkout.reported().at("compile")["libraries"]

        assertThat(libraries).isEqualTo(mapOf("main" to emptyList<String>(), "test" to listOf("project::lender", "fixtures::lender")))
    }

    @Test
    fun `reports the project itself as the provider when it uses its own test fixtures`() {
        androidLint(project)
        project.pluginManager.apply("java-library")
        project.pluginManager.apply("java-test-fixtures")
        val model = checkout.file("build/intermediates/lint_model/Release/module.xml")
        checkout.file("build.gradle").setLastModified(model.lastModified() + 2_000)

        val libraries = checkout.reported().at("compile")["libraries"]

        assertThat(libraries).isEqualTo(mapOf("main" to emptyList<String>(), "test" to listOf("fixtures:${project.path}")))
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
        val jar = File(repository, "added-1.jar").path

        script.setLastModified(model.lastModified() + 2_000)
        val after = checkout.reported().at("compile")["libraries"]
        script.setLastModified(model.lastModified() - 2_000)
        val before = checkout.reported().at("compile")["libraries"]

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

        assertThat(checkout.reported().at("compile")["libraries"]).isEqualTo(mapOf("screenshotTest" to listOf("project::beside")))
    }

    @Test
    fun `reports what each source set type compiles against when a variant has a classpath for it`() {
        androidLint(project)
        project.tasks.register("lintAnalyzeDebugAndroidTest", AndroidLintAnalysisTask::class.java) {
            it.lintModelDirectory.set(project.layout.buildDirectory.dir("intermediates/android_test_lint_model/Debug"))
        }
        project.extensions.add("android", Android(LintSettings(null, null)))
        project.configurations.create("debugCompileClasspath")
        listOf("ScreenshotTest", "AndroidTest", "UnitTest", "Benchmark").forEach { project.configurations.create("debug${it}CompileClasspath") }
        checkout.file("src/screenshotTestDebug/kotlin/Shot.kt")
        checkout.file("src/androidTest/kotlin/OnDevice.kt")
        checkout.file("src/main/kotlin/A.kt")
        checkout.file("src/test/kotlin/ATest.kt")

        val libraries = checkout.reported().at("compile")["libraries"] as Map<*, *>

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

        assertThat(checkout.reported().at("compile")["libraries"]).isEqualTo(mapOf("screenshotTest" to listOf("lint:$jar")))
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

        assertThat(checkout.reported().at("compile")["apart"]).isEqualTo(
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

        assertThat(checkout.reported().at("compile")["apart"]).isEqualTo(
            mapOf("from" to "debug", "test" to mapOf("Release" to mapOf("lacks" to listOf("project::beside"), "has" to emptyList<String>())))
        )
    }

    @Test
    fun `skips variants with identical declarations or resolved dependencies`() {
        variants()
        val alike = checkout.reported().at("compile")["apart"]
        project.dependencies.add("debugImplementation", checkout.child("shared"))
        val same = checkout.reported().at("compile")["apart"]

        assertThat(alike).isNull()
        assertThat(same).isNull()
    }

    @Test
    fun `skips variants Gradle cannot fully resolve`() {
        variants()
        project.dependencies.add("debugImplementation", checkout.child("beside").also { it.configurations.create("default") })
        project.dependencies.add("debugImplementation", "lib:missing:1")

        assertThat(checkout.reported().at("compile")["apart"]).isNull()
    }

    @Test
    fun `skips classpath comparison if Gradle cannot fully resolve a nondefault variant`() {
        variants()
        project.dependencies.add("debugImplementation", checkout.child("beside").also { it.configurations.create("default") })
        project.dependencies.add("releaseImplementation", "lib:missing:1")

        assertThat(checkout.reported().at("compile")["apart"]).isNull()
    }

    @Test
    fun `omits apart when a variant disallows compile classpath resolution`() {
        variants()
        project.dependencies.add("debugImplementation", checkout.child("beside").also { it.configurations.create("default") })
        project.configurations.getByName("releaseCompileClasspath").isCanBeResolved = false

        assertThat(checkout.reported().at("compile")["apart"]).isNull()
    }

    @Test
    fun `reports no compile dependencies for a source set kind that disallows classpath resolution`() {
        androidLint(project)
        project.extensions.add("android", Android(LintSettings(null, null)))
        project.configurations.create("debugScreenshotTestCompileClasspath").isCanBeResolved = false
        project.dependencies.add("debugScreenshotTestCompileClasspath", checkout.child("beside").also { it.configurations.create("default") })
        checkout.file("src/screenshotTestDebug/kotlin/Shot.kt")

        assertThat(checkout.reported().at("compile")["libraries"]).isEqualTo(mapOf("screenshotTest" to emptyList<String>()))
    }

    @Test
    fun `reports no variant differences when Android variants lack compile classpaths`() {
        androidLint(project, usual = "Debug")
        project.extensions.add("android", Android(LintSettings(null, null)))

        assertThat(checkout.reported().at("compile")["apart"]).isNull()
    }

    @Test
    fun `non-Android projects have no variant differences`() {
        androidLint(project, usual = "Debug")
        project.configurations.create("debugCompileClasspath").extendsFrom(project.configurations.create("debugImplementation"))
        project.configurations.create("releaseCompileClasspath")
        project.dependencies.add("debugImplementation", checkout.child("beside").also { it.configurations.create("default") })

        assertThat(checkout.reported().at("compile")["apart"]).isNull()
    }

    @Test
    fun `sorts models by task name when lint targets one variant and there's no default variant`() {
        project.tasks.register("lint", AndroidLintTask::class.java)
        for (variant in listOf("Release", "Debug")) {
            project.tasks.register("generate${variant}LintModel", LintModelWriterTask::class.java) {
                it.outputDirectory.set(project.layout.buildDirectory.dir("lint/$variant"))
            }
        }

        assertThat(checkout.reported().at("compile")["models"]).isEqualTo(listOf("build/lint/Debug", "build/lint/Release"))
    }

    @Test
    fun `omits compile information when the Android Gradle plugin registers no lint task`() {
        assertThat(checkout.reported()["compile"]).isNull()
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
