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

package com.toasttab.entangler.analyzer.lint.tool

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.tool.ToolHalf
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import com.toasttab.entangler.analyzer.lint.settings.LintFolders
import com.toasttab.entangler.analyzer.lint.settings.LintSettings
import com.toasttab.entangler.analyzer.lint.tool.late.LateChecks
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val NAMING =
    "class Probe {\n    val screen = \"@layout/screen\"\n    val absent = \"@layout/absent\"\n    val greeting = \"@string/greeting\"\n}\n"

internal fun ToolHalf<LintSettings>.lint(root: Path, checks: Path, file: Path, sourceSet: String): List<String> {
    val report = root.resolve("report.xml")
    val partial = root.resolve("partial").takeIf { sourceSet != "MAIN" }
    val test = if (partial == null) "" else " test=\"true\""
    val kept = if (partial == null) "" else " partial-results-dir=\"$partial\""
    val descriptor =
        """
        <project incomplete="true">
        <root dir="$root"/>
        <module name="app" android="false" library="false" compute_source_roots="false"$kept>
        <src file="$file"$test/>
        <lint-checks jar="$checks"/>
        </module>
        </project>
        """.trimIndent()
    val project = root.resolve("project.xml").also { it.writeText(descriptor) }
    file.parent.createDirectories()
    file.writeText(NAMING)
    val cache = root.resolve("cache").createDirectories()
    val settings =
        LintSettings(
            args = listOf("--project", "$project", "--xml", "$report", "--quiet", "--offline", "--fullpath", "--cache-dir", "$cache"),
            report = report.toString(),
            empty = root.resolve("empty").createDirectories().toString(),
            beside = emptyList(),
            checkTestSources = true,
            everyResource = false,
            manifestUnsure = null,
            sourceSet = sourceSet,
            resources = listOf(root.resolve("app/src/main/res").toString()),
            resourcesStamp = "one",
            partial = partial?.toString(),
            backported = emptyList(),
            folders = LintFolders(emptyList(), emptyList(), emptyList()),
            model = null,
            synced = emptyList(),
            origin = file.toString(),
        )
    return analyze(ToolRequest(file.toString(), NAMING, root.toString(), "app", 2, settings)).findings.map { "${it.rule} ${it.line}" }
}

private fun ToolHalf<LintSettings>.lintLayout(root: Path, checks: Path, file: Path, beside: List<Path>): List<String> {
    val report = root.resolve("report.xml")
    val listed = (listOf(file) + beside).joinToString("\n") { "<resource file=\"$it\"/>" }
    val descriptor =
        """
        <project incomplete="true">
        <root dir="$root"/>
        <module name="app" android="true" library="false" compute_source_roots="false">
        $listed
        <lint-checks jar="$checks"/>
        </module>
        </project>
        """.trimIndent()
    val project = root.resolve("project.xml").also { it.writeText(descriptor) }
    val cache = root.resolve("cache").createDirectories()
    val settings =
        LintSettings(
            args = listOf("--project", "$project", "--xml", "$report", "--quiet", "--offline", "--fullpath", "--cache-dir", "$cache"),
            report = report.toString(),
            empty = root.resolve("empty").createDirectories().toString(),
            beside = emptyList(),
            checkTestSources = true,
            everyResource = true,
            manifestUnsure = null,
            sourceSet = "",
            resources = emptyList(),
            resourcesStamp = "",
            partial = null,
            backported = emptyList(),
            folders = LintFolders(emptyList(), emptyList(), emptyList()),
            model = null,
            synced = emptyList(),
            origin = file.toString(),
        )
    return analyze(ToolRequest(file.toString(), file.readText(), root.toString(), "app", 2, settings)).findings.map { "${it.rule} ${it.line}" }
}

class DeferredResourcesTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `each layout check uses the project's current list of module resources`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), LateChecks::class.java)
        val layouts = root.resolve("app/src/main/res/layout").createDirectories()
        val row = layouts.resolve("row.xml")
        val screen = layouts.resolve("screen.xml")
        screen.writeText("<merge>\n    <include layout=\"@layout/row\"/>\n    <include layout=\"@layout/absent\"/>\n</merge>\n")

        val (before, after) =
            withLint { half ->
                val before = half.lintLayout(root, checks, screen, emptyList())
                row.writeText("<merge/>\n")
                before to half.lintLayout(root, checks, screen, listOf(row))
            }

        assertThat(before).isEmpty()
        assertThat(after).containsExactly("IncludesLayout 2")
    }

    @Test
    fun `test checks see module resources only when resolving deferred checks after scanning the code`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), LateChecks::class.java)
        val resources = root.resolve("app/src/main/res")
        resources.resolve("layout").createDirectories().resolve("screen.xml").writeText("<merge/>\n")
        val strings = "<resources><string name=\"greeting\">Hello</string></resources>\n"
        resources.resolve("values").createDirectories().resolve("strings.xml").writeText(strings)

        val (main, test, fixture) =
            withLint { half ->
                Triple(
                    half.lint(root, checks, root.resolve("app/src/main/kotlin/Probe.kt"), "MAIN"),
                    half.lint(root, checks, root.resolve("app/src/test/kotlin/Probe.kt"), "UNIT_TESTS"),
                    half.lint(root, checks, root.resolve("app/src/testFixtures/kotlin/Probe.kt"), "TEST_FIXTURES"),
                )
            }

        assertThat(main).containsExactly("NamesLayout 2", "NamesString 4")
        assertThat(test).containsExactly("NamesLayout 2")
        assertThat(fixture).containsExactly("NamesLayout 2")
    }
}
