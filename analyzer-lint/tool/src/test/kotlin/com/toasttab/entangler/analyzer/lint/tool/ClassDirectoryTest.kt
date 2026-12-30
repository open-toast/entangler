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
import com.toasttab.entangler.analyzer.lint.tool.resolved.ResolvingChecks
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import javax.tools.ToolProvider
import kotlin.io.path.copyTo
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.name
import kotlin.io.path.writeText

private const val COMPILED = "com.toasttab.entangler.analyzer.lint.tool.compiled"

private val USING =
    """
    package app

    import $COMPILED.PROBED_GONE
    import $COMPILED.PROBED_STAYS
    import $COMPILED.probedGone
    import lib.deep.Added
    import lib.deep.Stays

    fun use(): Int =
        probedGone() + PROBED_GONE + PROBED_STAYS + Stays.probedBefore() + Stays.probedAfter() + Added.probedAdded()
    """.trimIndent() + "\n"

private val STAYING =
    """
    package app

    import $COMPILED.PROBED_STAYS

    fun stay(): Int =
        PROBED_STAYS
    """.trimIndent() + "\n"

private fun kotlinClasses(classes: Path) {
    val built = Path.of(ClassDirectoryTest::class.java.protectionDomain.codeSource.location.toURI())
    listOf(COMPILED.replace('.', '/'), "META-INF").forEach { directory ->
        val copies = classes.resolve(directory).createDirectories()
        Files.list(built.resolve(directory)).use { files -> files.toList() }.forEach { it.copyTo(copies.resolve(it.name)) }
    }
}

private fun javaClasses(work: Path, classes: Path, vararg bodies: Pair<String, String>) {
    val sources = work.resolve("lib/deep").createDirectories()
    val files =
        bodies.map { (name, body) ->
            sources.resolve("$name.java").also { it.writeText("package lib.deep;\npublic class $name { $body }\n") }.toString()
        }
    val exit = ToolProvider.getSystemJavaCompiler().run(null, null, null, "--release", "21", "-d", classes.toString(), *files.toTypedArray())
    check(exit == 0) { "javac failed" }
}

class ClassDirectoryTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `a new lint environment resolves the current classes after a class directory is rebuilt`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), ResolvingChecks::class.java)
        val file = root.resolve("app/src/main/kotlin/Probed.kt")
        val classes = root.resolve("classes")
        kotlinClasses(classes)
        javaClasses(root.resolve("first"), classes, "Stays" to "public static int probedBefore() { return 1; }")

        val (before, after) =
            withLint { half ->
                half.lintMain(root, checks, file, STAYING, classes = listOf(classes), environment = "first")
                val before = half.lintMain(root, checks, file, USING, classes = listOf(classes), environment = "first")
                classes.resolve("${COMPILED.replace('.', '/')}/GoneKt.class").deleteExisting()
                javaClasses(
                    root.resolve("second"),
                    classes,
                    "Stays" to "public static int probedAfter() { return 2; }",
                    "Added" to "public static int probedAdded() { return 3; }",
                )
                before to half.lintMain(root, checks, file, USING, classes = listOf(classes), environment = "second")
            }

        assertThat(before.reused).isTrue()
        assertThat(told(before, "ResolvesNames"))
            .containsExactly(
                "10 probedGone() is a method",
                "10 PROBED_GONE is a field",
                "10 PROBED_STAYS is a field",
                "10 probedBefore() is a method",
                "10 probedAfter() is nothing",
                "10 probedAdded() is nothing",
            )
        assertThat(after.reused).isFalse()
        assertThat(told(after, "ResolvesNames"))
            .containsExactly(
                "10 probedGone() is nothing",
                "10 PROBED_GONE is nothing",
                "10 PROBED_STAYS is a field",
                "10 probedBefore() is nothing",
                "10 probedAfter() is a method",
                "10 probedAdded() is a method",
            )
        assertThat(after.findings.map { it.rule }.distinct()).containsExactly("ResolvesNames")
    }
}
