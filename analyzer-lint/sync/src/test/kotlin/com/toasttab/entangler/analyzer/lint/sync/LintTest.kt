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

package com.toasttab.entangler.analyzer.lint.sync

import com.android.build.gradle.internal.lint.AndroidLintAnalysisTask
import com.android.build.gradle.internal.lint.AndroidLintTask
import com.android.build.gradle.internal.lint.LintModelWriterTask
import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.sync.Android
import com.toasttab.entangler.sync.Checkout
import com.toasttab.entangler.sync.LintSettings
import com.toasttab.entangler.sync.POM
import com.toasttab.entangler.sync.androidLint
import com.toasttab.entangler.sync.at
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import kotlin.io.path.createDirectories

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

class LintTest(
    @param:TempDir private val temporary: Path
) {
    private val checkout = Checkout(temporary.resolve("checkout").createDirectories())
    private val project = checkout.project

    @Test
    fun `reports the lint version, settings and checks`() {
        androidLint(project)
        project.extensions.add("android", Android(LintSettings(project.file("lint.xml"), project.file("lint-baseline.xml"))))
        project.configurations.create("lintChecks")
        project.dependencies.add("lintChecks", project.files("build-logic/lint-checks/build/libs/lint-checks.jar"))

        val reported = checkout.reported().at("sections").at("lint")

        assertThat(reported.getValue("groovy") as List<*>).isNotEmpty()
        assertThat((reported.getValue("groovy") as List<*>).all { File(it.toString()).isFile }).isTrue()
        assertThat(reported - "groovy").isEqualTo(
            mapOf(
                "agp" to "9.5.1",
                "version" to null,
                "checks" to listOf("build-logic/lint-checks/build/libs/lint-checks.jar"),
                "config" to "lint.xml",
                "baseline" to "lint-baseline.xml",
                "dependencies" to false,
                "classpath" to emptyList<String>(),
                "variants" to FOLLOWED
            )
        )
    }

    @Test
    fun `reports a local lint checks project's jar and runtime dependencies`() {
        androidLint(project)
        val fetched = checkout.file("repository/lib/added/1/added-1.jar")
        checkout.file("repository/lib/added/1/added-1.pom", POM)
        project.repositories.maven { it.url = checkout.file("repository/marker").parentFile.toURI() }
        val rules = checkout.child("rules")
        rules.pluginManager.apply("java-library")
        rules.dependencies.add("implementation", "lib:added:1")
        rules.dependencies.add("compileOnly", rules.files("libs/lint-api.jar"))
        project.configurations.create("lintChecks")
        project.dependencies.add("lintChecks", rules)
        project.dependencies.add("lintChecks", project.files("rules/checks.txt"))

        val checks = checkout.reported().at("sections").at("lint")["checks"]

        assertThat(checks).isEqualTo(listOf("rules/build/libs/rules.jar", "repository/lib/added/1/${fetched.name}"))
    }

    @Test
    fun `reports Gradle's error for unresolved lint checks and omits lint runtime jars`() {
        androidLint(project)
        project.configurations.create("lintChecks")
        project.dependencies.add("lintChecks", "lib:missing:1")

        val lint = checkout.reported().at("sections").at("lint")

        assertThat(lint["unable"] as String).endsWith("Could not resolve all files for configuration ':lintChecks'.")
        assertThat(lint["checks"]).isNull()
        assertThat(lint["classpath"]).isNull()
    }

    @Test
    fun `uses the lint jars from the first task that runs lint`() {
        androidLint(project)
        val fetched = temporary.resolve("fetched").createDirectories().toRealPath().resolve("lint-gradle-32.5.1.jar").toFile()
        project.tasks.named("lintAnalyzeDebug", AndroidLintAnalysisTask::class.java) { it.lintTool.classpath.from(fetched) }
        project.tasks.named("lintRelease", AndroidLintTask::class.java) { it.lintTool.classpath.from(project.file("other.jar")) }

        assertThat(checkout.reported().at("sections").at("lint")["classpath"]).isEqualTo(listOf(fetched.path))
    }

    @Test
    fun `uses the plugin's lint configuration to resolve jars when no task runs lint`() {
        project.tasks.register("generateDebugLintModel", LintModelWriterTask::class.java) {
            it.outputDirectory.set(project.layout.buildDirectory.dir("lint/Debug"))
        }
        val fetched = temporary.resolve("fetched").createDirectories().toRealPath().resolve("lint-gradle-32.5.1.jar").toFile()
        project.configurations.create("androidLintTool")
        project.dependencies.add("androidLintTool", project.files(fetched))

        assertThat(checkout.reported().at("sections").at("lint")["classpath"]).isEqualTo(listOf(fetched.path))
    }

    @Test
    fun `reports Gradle's jar resolution error alongside the rest of the lint settings`() {
        androidLint(project)
        project.tasks.named("lintAnalyzeDebug", AndroidLintAnalysisTask::class.java) {
            it.lintTool.classpath.from(project.provider<Any> { error("Could not find com.android.tools.lint:lint-gradle:32.5.1.") })
        }

        val lint = checkout.reported().at("sections").at("lint")

        assertThat(lint["unable"] as String).endsWith("Could not find com.android.tools.lint:lint-gradle:32.5.1.")
        assertThat(lint["classpath"]).isNull()
        assertThat(lint["agp"]).isEqualTo("9.5.1")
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

        val variants = checkout.reported().at("sections").at("lint")["variants"] as Map<*, *>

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

        val jvm = checkout.reported().at("sections").at("lint")
        val bare = checkout.reported(other).at("sections").at("lint")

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

        assertThat(checkout.reported().at("sections").at("lint")["dependencies"]).isEqualTo(true)
        assertThat(checkout.reported(other).at("sections").at("lint")["dependencies"]).isEqualTo(false)
    }

    @Test
    fun `ignores lint settings that aren't files`() {
        androidLint(project)
        project.extensions.add("android", Android(LintSettings("lint.xml", project.file("lint-baseline.xml"))))

        val lint = checkout.reported().at("sections").at("lint")

        assertThat(lint["config"]).isNull()
        assertThat(lint["baseline"]).isEqualTo("lint-baseline.xml")
    }

    @Test
    fun `omits lint when the Android Gradle plugin registers no lint task`() {
        assertThat(checkout.reported().at("sections")["lint"]).isNull()
    }

    @Test
    fun `defaults to skipping dependency checks when the lint setting is unreadable`() {
        androidLint(project)
        project.extensions.add("lint", Unreadable())

        assertThat(checkout.reported().at("sections").at("lint")["dependencies"]).isEqualTo(false)
    }
}

class Unreadable {
    val checkDependencies: Boolean
        get() = error("not known")
}
