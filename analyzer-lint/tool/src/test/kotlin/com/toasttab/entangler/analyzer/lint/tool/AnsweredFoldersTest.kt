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
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.ServiceLoader
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import kotlin.io.path.createDirectories
import kotlin.io.path.name
import kotlin.io.path.outputStream
import kotlin.io.path.readBytes
import kotlin.io.path.writeText

private const val SOURCE = "class Probe\n"
private val SHARED = listOf(ToolHalf::class.java.packageName, LintSettings::class.java.packageName)

private class SharedParent : ClassLoader(getPlatformClassLoader()) {
    private val worker = SharedParent::class.java.classLoader

    override fun loadClass(name: String, resolve: Boolean): Class<*> =
        if (name.substringBeforeLast('.') in SHARED) worker.loadClass(name) else super.loadClass(name, resolve)
}

private fun checksJar(jar: Path): Path {
    val manifest = Manifest()
    manifest.mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
    manifest.mainAttributes.putValue("Lint-Registry-v2", FolderChecks::class.java.name)
    val directory = FolderChecks::class.java.packageName.replace('.', '/')
    val classes = Path.of(FolderChecks::class.java.protectionDomain.codeSource.location.toURI()).resolve(directory)
    JarOutputStream(jar.outputStream(), manifest).use { out ->
        Files.list(classes).use { files -> files.sorted().toList() }.forEach {
            out.putNextEntry(JarEntry("$directory/${it.name}"))
            out.write(it.readBytes())
            out.closeEntry()
        }
    }
    return jar
}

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
        val checks = checksJar(root.resolve("checks.jar"))
        val tests = root.resolve("app/src/test/kotlin")
        val classpath = System.getProperty("java.class.path").split(File.pathSeparator).map { File(it).toURI().toURL() }
        val thread = Thread.currentThread()
        val previous = thread.contextClassLoader
        URLClassLoader(classpath.toTypedArray(), SharedParent()).use { loader ->
            thread.contextClassLoader = loader
            try {
                @Suppress("UNCHECKED_CAST")
                val half = ServiceLoader.load(ToolHalf::class.java, loader).first() as ToolHalf<LintSettings>

                val test = half.lint(root, checks, tests.resolve("Probe.kt"), "UNIT_TESTS", listOf(tests))
                val main = half.lint(root, checks, root.resolve("app/src/main/kotlin/Probe.kt"), "MAIN", emptyList())
                (half as AutoCloseable).close()

                assertThat(test.findings.map { "${it.rule} ${it.file} ${it.line}" }).containsExactly("InUnitTestFolder $tests/Probe.kt 1")
                assertThat(main.findings).isEmpty()
                assertThat(main.reused).isTrue()
            } finally {
                thread.contextClassLoader = previous
            }
        }
    }

    @Test
    fun `leaves classes without folder getters unchanged`() {
        val other = checkNotNull(SharedParent::class.java.getResourceAsStream("SharedParent.class")).use { it.readBytes() }

        assertThat(AnsweredFolders.answering(other)).isNull()
    }
}
