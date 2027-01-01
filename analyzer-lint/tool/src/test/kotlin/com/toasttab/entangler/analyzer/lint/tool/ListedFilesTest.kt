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
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import com.toasttab.entangler.analyzer.lint.settings.LintFolders
import com.toasttab.entangler.analyzer.lint.settings.LintSettings
import com.toasttab.entangler.analyzer.lint.tool.listing.ListingChecks
import com.toasttab.entangler.analyzer.lint.tool.listing.SettlingChecks
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private const val PLAINLY = "class Probe {\n    val plain = \"plain\"\n    val settled = \"settled\"\n}\n"
private const val WHOLLY = "class Probe {\n    val whole = \"whole\"\n}\n"
internal const val COUNTING = "class Probe {\n    val plain = \"plain\"\n    val counted = \"counted\"\n}\n"

internal fun ToolHalf<LintSettings>.lintListed(
    root: Path,
    checks: Path,
    file: Path,
    content: String,
    library: Boolean,
    sourceSet: String = "MAIN"
): ToolReply {
    val report = root.resolve("report.xml")
    val partial = root.resolve("partial").takeIf { sourceSet != "MAIN" }
    val test = if (partial == null) "" else " test=\"true\""
    val kept = if (partial == null) "" else " partial-results-dir=\"$partial\""
    val descriptor =
        """
        <project incomplete="true">
        <root dir="$root"/>
        <module name="app" android="false" library="$library" compute_source_roots="false"$kept>
        <src file="$file"$test/>
        <lint-checks jar="$checks"/>
        </module>
        </project>
        """.trimIndent()
    val project = root.resolve("project.xml").also { it.writeText(descriptor) }
    file.parent.createDirectories()
    file.writeText(content)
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
            partial = partial?.toString(),
            backported = emptyList(),
            folders = LintFolders(emptyList(), emptyList(), emptyList()),
            model = null,
            synced = emptyList(),
            origin = file.toString(),
        )
    return analyze(ToolRequest(file.toString(), content, root.toString(), "app-$library", 2, settings))
}

internal fun rules(reply: ToolReply): List<String> =
    reply.findings.map { "${it.rule} ${it.line}" }

class ListedFilesTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `reports library findings when the check only lists module files for app-specific findings`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), SettlingChecks::class.java)
        val main = root.resolve("app/src/main/kotlin/Probe.kt")
        val test = root.resolve("app/src/test/kotlin/ProbeTest.kt")

        val (inMain, inTest) =
            withLint { half ->
                val inMain = half.lintListed(root, checks, main, PLAINLY, library = true)
                inMain to half.lintListed(root, checks, test, PLAINLY, library = true, "UNIT_TESTS")
            }

        assertThat(rules(inMain)).containsExactly("PlainString 2")
        assertThat(inMain.note).isNull()
        assertThat(rules(inTest)).containsExactly("PlainString 2")
        assertThat(inTest.note).isNull()
    }

    @Test
    fun `reports a file-wide finding with the file but no line number`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), SettlingChecks::class.java)
        val main = root.resolve("app/src/main/kotlin/Probe.kt")

        val reply = withLint { it.lintListed(root, checks, main, WHOLLY, library = true) }

        assertThat(reply.findings.map { "${it.rule} ${it.file} ${it.line}" }).containsExactly("PlainString $main 0")
    }

    @Test
    fun `suppresses all findings and names the issues of a check that lists module files to decide a finding`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), SettlingChecks::class.java)
        val main = root.resolve("app/src/main/kotlin/Probe.kt")
        val test = root.resolve("app/src/test/kotlin/ProbeTest.kt")

        val (inMain, inTest) =
            withLint { half ->
                val inMain = half.lintListed(root, checks, main, PLAINLY, library = false)
                inMain to half.lintListed(root, checks, test, PLAINLY, library = false, "UNIT_TESTS")
            }

        val note = "lint here has one of the module's files, so it could not check PlainString, SettledString, whose checks list them"
        assertThat(rules(inMain)).isEmpty()
        assertThat(inMain.note).isEqualTo(note)
        assertThat(rules(inTest)).isEmpty()
        assertThat(inTest.note).isEqualTo(note)
    }

    @Test
    fun `if a check lists files before reading any, suppresses its findings and names its build-breaking issue`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), ListingChecks::class.java)
        val main = root.resolve("app/src/main/kotlin/Probe.kt")

        val reply = withLint { it.lintListed(root, checks, main, COUNTING, library = true) }

        assertThat(rules(reply)).containsExactly("PlainString 2")
        assertThat(reply.note).isEqualTo("lint here has one of the module's files, so it could not check CountedString, whose checks list them")
        assertThat(reply.unchecked).containsExactly("CountedString")
    }
}
