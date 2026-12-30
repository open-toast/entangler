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
import com.toasttab.entangler.analyzer.lint.tool.listing.ListingChecks
import com.toasttab.entangler.analyzer.lint.tool.planted.FolderChecks
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.PrintStream
import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private const val SOURCE = "class Probe\n"
private const val PROJECT = "com.android.tools.lint.detector.api.Project"
private const val UNREAD = "com/android/tools/lint/detector/api/Project.class"

private class Unreadable(
    classpath: Array<URL>,
    private val hidden: String
) : URLClassLoader(classpath, SharedParent()) {
    override fun getResourceAsStream(name: String): InputStream? =
        if (name == hidden) null else super.getResourceAsStream(name)
}

private fun ToolHalf<LintSettings>.lint(root: Path, checks: Path, file: Path, sourceSet: String, folders: LintFolders): ToolReply {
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
            folders = folders,
        )
    return analyze(ToolRequest(file.toString(), SOURCE, root.toString(), "app", 2, settings))
}

class AnsweredFoldersTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `lint checks get test and fixture folders by kind for test files and none for main files`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), FolderChecks::class.java)
        val (tests, instrumented, fixtures) = listOf("test", "androidTest", "testFixtures").map { root.resolve("app/src/$it/kotlin") }
        val told = LintFolders(listOf("$tests"), listOf("$instrumented"), listOf("$fixtures"))
        val none = LintFolders(emptyList(), emptyList(), emptyList())

        val (inTests, main) =
            withLint { half ->
                val inTests =
                    listOf(tests to "UNIT_TESTS", instrumented to "INSTRUMENTATION_TESTS", fixtures to "TEST_FIXTURES").map { (folder, kind) ->
                        half.lint(root, checks, folder.resolve("Probe.kt"), kind, told)
                    }
                inTests to half.lint(root, checks, root.resolve("app/src/main/kotlin/Probe.kt"), "MAIN", none)
            }

        assertThat(inTests.map { reply -> reply.findings.map { "${it.rule} ${it.file} ${it.line}" } })
            .containsExactly(
                listOf("InUnitTestFolder $tests/Probe.kt 1"),
                listOf("InInstrumentedTestFolder $instrumented/Probe.kt 1"),
                listOf("InTestFixturesFolder $fixtures/Probe.kt 1"),
            )
            .inOrder()
        assertThat(main.findings).isEmpty()
        assertThat(main.reused).isTrue()
    }

    @Test
    fun `warns once per class loader and keeps lint's folders if Project was already loaded`() {
        val classpath = System.getProperty("java.class.path").split(File.pathSeparator).map { File(it).toURI().toURL() }
        val said = ByteArrayOutputStream()
        val errors = System.err

        val folders =
            URLClassLoader(classpath.toTypedArray(), SharedParent()).use { loader ->
                val project = Class.forName(PROJECT, true, loader)
                val answered = loader.loadClass(AnsweredFolders::class.java.name)
                val install = answered.getMethod("install")
                System.setErr(PrintStream(said, true))
                try {
                    install.invoke(answered.getField("INSTANCE").get(null))
                    install.invoke(answered.getField("INSTANCE").get(null))
                } finally {
                    System.setErr(errors)
                }
                project.declaredMethods.map { it.name }.filter { it.endsWith("SourceFolders\$stock") }
            }

        assertThat(said.toString().lines().filter { it.isNotEmpty() }).hasSize(1)
        assertThat(
            said.toString()
        ).startsWith(
            "entangler: lint's projects name no test or test-fixture source folders, nor tell which checks list files: java.lang.LinkageError"
        )
        assertThat(folders).isEmpty()
    }

    @Test
    fun `warns and keeps lint's folder choices if the class loader cannot read lint's Project class`() {
        val classpath = System.getProperty("java.class.path").split(File.pathSeparator).map { File(it).toURI().toURL() }
        val said = ByteArrayOutputStream()
        val errors = System.err

        val folders =
            Unreadable(classpath.toTypedArray(), UNREAD).use { loader ->
                val answered = loader.loadClass(AnsweredFolders::class.java.name)
                System.setErr(PrintStream(said, true))
                try {
                    answered.getMethod("install").invoke(answered.getField("INSTANCE").get(null))
                } finally {
                    System.setErr(errors)
                }
                Class.forName(PROJECT, true, loader).declaredMethods.map { it.name }.filter { it.endsWith("SourceFolders\$stock") }
            }

        assertThat(said.toString())
            .isEqualTo(
                "entangler: lint's projects name no test or test-fixture source folders, nor tell which checks list files: java.lang.IllegalStateException: no $UNREAD\n"
            )
        assertThat(folders).isEmpty()
    }

    @Test
    fun `disables file-listing checks and names their issues if lint cannot track which checks list files`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), ListingChecks::class.java)
        val errors = System.err

        System.setErr(PrintStream(ByteArrayOutputStream(), true))
        val reply =
            try {
                withLint({
                    Unreadable(it, UNREAD)
                }) { it.lintListed(root, checks, root.resolve("app/src/main/kotlin/Probe.kt"), COUNTING, library = true) }
            } finally {
                System.setErr(errors)
            }

        assertThat(rules(reply)).isEmpty()
        assertThat(reply.note)
            .isEqualTo(
                "lint here has one of the module's files, so it could not check CountedString, PlainString, SettledString, whose checks list them"
            )
    }

    @Test
    fun `leaves classes without folder getters unchanged`() {
        val other = checkNotNull(SharedParent::class.java.getResourceAsStream("SharedParent.class")).use { it.readBytes() }

        assertThat(AnsweredFolders.answering(other)).isNull()
    }
}
