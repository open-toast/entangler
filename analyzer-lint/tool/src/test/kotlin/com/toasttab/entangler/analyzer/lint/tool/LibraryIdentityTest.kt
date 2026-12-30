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

import com.android.tools.lint.AnsweredVariant
import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.tool.ToolOutcome
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.lint.tool.modeled.ModelChecks
import com.toasttab.entangler.analyzer.lint.tool.shelved.Shelf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.name
import kotlin.io.path.outputStream
import kotlin.io.path.readBytes
import kotlin.io.path.writeText

private const val SHELVED = "com.toasttab.entangler.analyzer.lint.tool.shelved"
private const val UNREAD = "com/android/tools/lint/ManualProject.class"
private const val RESTRICTED =
    "3 RestrictedApi Shelf.label can only be accessed from within the same library group " +
        "(referenced groupId=`org.example.shelves` from groupId=`org.example.reader`)"

private val READING =
    """
    class Reader {
        fun read(shop: $SHELVED.Shop): String =
            shop.shelf.label
    }
    """.trimIndent() + "\n"

private fun shelves(jar: Path): Path {
    val built = Path.of(Shelf::class.java.protectionDomain.codeSource.location.toURI())
    JarOutputStream(jar.outputStream()).use { out ->
        listOf(SHELVED.replace('.', '/'), "androidx/annotation").forEach { directory ->
            Files.list(built.resolve(directory)).use { files -> files.sorted().toList() }.forEach {
                out.putNextEntry(JarEntry("$directory/${it.name}"))
                out.write(it.readBytes())
                out.closeEntry()
            }
        }
    }
    return jar
}

private fun model(directory: Path, module: Path, libraries: Map<String, Path>): Path {
    val names = libraries.keys.map { "$it@jar" }
    val dependencies = names.joinToString("\n") { """<dependency name="$it" simpleName="${it.substringBeforeLast(':')}"/>""" }
    val described =
        libraries.entries.joinToString("\n") { (coordinates, jar) ->
            """<library name="$coordinates@jar" jars="$jar" resolved="$coordinates"/>"""
        }
    directory.createDirectories()
    directory
        .resolve("module.xml")
        .writeText(
            """
            <lint-module format="1" dir="$module" name=":app" type="LIBRARY" maven="org.example.reader:app:1.0" agpVersion="9.5.1"
                buildFolder="build" javaSourceLevel="17" compileTarget="android-36">
              <lintOptions/>
              <variant name="release"/>
            </lint-module>
            """.trimIndent()
        )
    directory
        .resolve("release.xml")
        .writeText(
            """
            <variant name="release" package="org.example.reader" minSdkVersion="27" targetSdkVersion="36"
                partialResultsDir="build/partial">
              <buildFeatures/>
              <sourceProviders>
                <sourceProvider manifests="src/main/AndroidManifest.xml" javaDirectories="src/main/kotlin"/>
              </sourceProviders>
              <artifact classOutputs="build/classes" type="MAIN" applicationId="org.example.reader"/>
            </variant>
            """.trimIndent()
        )
    directory
        .resolve("release-artifact-dependencies.xml")
        .writeText(
            """
            <dependencies>
              <compile roots="${names.joinToString(",")}">
            $dependencies
              </compile>
              <package roots="${names.joinToString(",")}">
            $dependencies
              </package>
            </dependencies>
            """.trimIndent()
        )
    directory.resolve("release-artifact-libraries.xml").writeText("<libraries>\n$described\n</libraries>\n")
    return directory
}

private fun told(reply: ToolReply): List<String> =
    reply.findings.map { "${it.line} ${it.rule} ${it.message}" }

class LibraryIdentityTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `matches build lint on group restrictions using library identities from the lint model`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), ModelChecks::class.java)
        val jar = shelves(root.resolve("shelf-1.0.jar"))
        val module = root.resolve("app")
        val built = model(root.resolve("model"), module, mapOf("org.example.shelves:shelf:1.0" to jar))
        val file = module.resolve("src/main/kotlin/Reader.kt")

        val (first, second) =
            withLint { half ->
                val first = half.lintMain(root, checks, file, READING, classes = listOf(jar), model = built)
                first to half.lintMain(root, checks, file, READING, classes = listOf(jar), model = built)
            }

        val findings = listOf("1 ModelGroup published in org.example.reader", "1 ModelPackage built as org.example.reader", RESTRICTED)
        assertThat(told(first)).containsExactlyElementsIn(findings)
        assertThat(first.note).isNull()
        assertThat(told(second)).containsExactlyElementsIn(findings)
        assertThat(second.reused).isTrue()
        assertThat(module.resolve("build").exists()).isFalse()
    }

    @Test
    fun `skips checks that need a missing lint model and lists their issues that would fail the build`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), ModelChecks::class.java)
        val jar = shelves(root.resolve("shelf-1.0.jar"))
        val file = root.resolve("app/src/main/kotlin/Reader.kt")

        val reply = withLint { it.lintMain(root, checks, file, READING, classes = listOf(jar)) }

        assertThat(told(reply)).isEmpty()
        assertThat(reply.note)
            .isEqualTo(
                "lint here has no lint model of the build for what these sources compile against now, so it could not check " +
                    "ModelPackage, RestrictedApi, whose checks ask for one"
            )
    }

    @Test
    fun `skips checks that look up jars synced after the model was written and runs other checks as usual`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), ModelChecks::class.java)
        val jar = shelves(root.resolve("shelf-1.0.jar"))
        val module = root.resolve("app")
        val whole = model(root.resolve("whole"), module, mapOf("org.example.shelves:shelf:1.0" to jar))
        val older = model(root.resolve("older"), module, mapOf("org.example.other:other:1.0" to root.resolve("other-1.0.jar")))
        val file = module.resolve("src/main/kotlin/Reader.kt")

        val (before, synced, unsynced) =
            withLint { half ->
                val before = half.lintMain(root, checks, file, READING, classes = listOf(jar), model = whole)
                val synced = half.lintMain(root, checks, file, READING, classes = listOf(jar), model = older, synced = listOf(jar))
                Triple(before, synced, half.lintMain(root, checks, file, READING, classes = listOf(jar), model = older))
            }

        val modeled = listOf("1 ModelGroup published in org.example.reader", "1 ModelPackage built as org.example.reader")
        assertThat(told(before)).contains(RESTRICTED)
        assertThat(told(synced)).containsExactlyElementsIn(modeled)
        assertThat(synced.note)
            .isEqualTo(
                "lint here has no lint model of the build for what these sources compile against now, so it could not check " +
                    "RestrictedApi, whose checks ask for one"
            )
        assertThat(told(unsynced)).containsExactlyElementsIn(modeled)
        assertThat(unsynced.note).isNull()
    }

    @Test
    fun `lint fails and logs once if it cannot identify checks that need the build model`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), ModelChecks::class.java)
        val file = root.resolve("app/src/main/kotlin/Reader.kt")
        val said = ByteArrayOutputStream()
        val errors = System.err

        System.setErr(PrintStream(said, true))
        val reply =
            try {
                withLint({ Unreadable(it, UNREAD) }) { half ->
                    half.lintMain(root, checks, file, "class Reader\n")
                    half.lintMain(root, checks, file, "class Reader\n")
                }
            } finally {
                System.setErr(errors)
            }

        assertThat(reply.outcome).isEqualTo(ToolOutcome.UNABLE)
        assertThat(reply.note).isEqualTo("this lint's project cannot tell which checks ask for the build's lint model")
        assertThat(said.toString())
            .isEqualTo(
                "entangler: lint's projects cannot tell which checks ask for the build's lint model: java.lang.IllegalStateException: no $UNREAD\n"
            )
    }

    @Test
    fun `leaves classes without a build variant getter unchanged`() {
        val other = checkNotNull(SharedParent::class.java.getResourceAsStream("SharedParent.class")).use { it.readBytes() }

        assertThat(AnsweredVariant.answering(other)).isNull()
    }
}
