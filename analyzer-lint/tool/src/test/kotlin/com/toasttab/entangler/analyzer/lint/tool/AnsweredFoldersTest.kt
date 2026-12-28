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

import com.android.tools.lint.detector.api.AnsweredFolders
import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.tool.ToolHalf
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import com.toasttab.entangler.analyzer.lint.settings.LintFolders
import com.toasttab.entangler.analyzer.lint.settings.LintSettings
import com.toasttab.entangler.analyzer.lint.tool.planted.FolderChecks
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private const val SOURCE = "class Probe\n"

private fun ToolHalf<LintSettings>.lint(root: Path, checks: Path, file: Path, sourceSet: String, unitTests: List<Path>): ToolReply {
    val report = root.resolve("report.xml")
    val test = if (sourceSet == "MAIN") "" else " test=\"true\""
    val descriptor =
        """
        <project incomplete="true">
        <root dir="$root"/>
        <module name="app" android="false" library="false" compute_source_roots="false">
        <src file="$file"$test/>
        <lint-checks jar="$checks"/>
        </module>
        </project>
        """.trimIndent()
    val project = root.resolve("project.xml").also { it.writeText(descriptor) }
    file.parent.createDirectories()
    file.writeText(SOURCE)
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
            resources = emptyList(),
            resourcesStamp = "",
            partial = null,
            backported = emptyList(),
            folders = LintFolders(unitTests.map { it.toString() }, emptyList(), emptyList()),
        )
    return analyze(ToolRequest(file.toString(), SOURCE, root.toString(), "app", 2, settings))
}

class AnsweredFoldersTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `checks get the project's unit test folders for unit tests and none for main sources`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), FolderChecks::class.java)
        val tests = root.resolve("app/src/test/kotlin")

        val (test, main) =
            withLint { half ->
                val test = half.lint(root, checks, tests.resolve("Probe.kt"), "UNIT_TESTS", listOf(tests))
                test to half.lint(root, checks, root.resolve("app/src/main/kotlin/Probe.kt"), "MAIN", emptyList())
            }

        assertThat(test.findings.map { "${it.rule} ${it.file} ${it.line}" }).containsExactly("InUnitTestFolder $tests/Probe.kt 1")
        assertThat(main.findings).isEmpty()
        assertThat(main.reused).isTrue()
    }

    @Test
    fun `leaves classes without folder getters unchanged`() {
        val other = checkNotNull(SharedParent::class.java.getResourceAsStream("SharedParent.class")).use { it.readBytes() }

        assertThat(AnsweredFolders.answering(other)).isNull()
    }
}
