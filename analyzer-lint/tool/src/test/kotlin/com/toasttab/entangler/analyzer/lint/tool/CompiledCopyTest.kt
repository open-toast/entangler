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
import com.toasttab.entangler.analyzer.lint.settings.LintSettings
import com.toasttab.entangler.analyzer.lint.tool.copies.CopyChecks
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.io.path.copyTo
import kotlin.io.path.createDirectories
import kotlin.io.path.name
import kotlin.io.path.outputStream
import kotlin.io.path.readBytes

private const val STALE = "com.toasttab.entangler.analyzer.lint.tool.stale"
private const val RULE = "ReadsCalls"

private val OWN =
    """
    package $STALE

    fun probedOwn(more: Int = 0): Int =
        more

    @Marked
    fun probedBare(more: Int = 0): Int =
        more

    fun probedSame(): Int =
        3

    fun own(): Int =
        probedOwn() + probedBare() + probedSame()
    """.trimIndent() + "\n"

private val USES =
    """
    package app

    import $STALE.probedBare
    import $STALE.probedOwn
    import $STALE.probedSame

    fun use(): Int =
        probedOwn() + probedBare() + probedSame()
    """.trimIndent() + "\n"

private val NAMED =
    """
    @file:JvmMultifileClass
    @file:JvmName("Steps")

    package $STALE

    fun probedNamed(more: Int = 0): Int =
        more

    class ProbedCaller {
        fun named(): Int =
            probedNamed() + probedOther()
    }
    """.trimIndent() + "\n"

private val OTHER =
    """
    @file:JvmMultifileClass
    @file:JvmName("Steps")

    package $STALE

    @Marked
    fun probedOther(more: Int = 0): Int =
        more
    """.trimIndent() + "\n"

private val HELD =
    """
    package $STALE

    class ProbedHeld {
        fun probedMember(more: Int = 0): Int =
            more
    }
    """.trimIndent() + "\n"

private val HOLDS =
    """
    package app

    import $STALE.ProbedGiver

    fun hold(): Int =
        ProbedGiver().probedGive().probedMember()
    """.trimIndent() + "\n"

private fun compiled(): Map<String, Path> {
    val built = Path.of(CompiledCopyTest::class.java.protectionDomain.codeSource.location.toURI())
    return listOf(STALE.replace('.', '/'), "META-INF").flatMap { directory ->
        Files.list(built.resolve(directory)).use { files -> files.sorted().toList() }.map { "$directory/${it.name}" to it }
    }.toMap()
}

private fun directory(classes: Path): Path {
    compiled().forEach { (name, file) -> file.copyTo(classes.resolve(name).also { it.parent.createDirectories() }) }
    return classes
}

private fun jar(jar: Path): Path {
    JarOutputStream(jar.outputStream()).use { out ->
        compiled().forEach { (name, file) ->
            out.putNextEntry(JarEntry(name))
            out.write(file.readBytes())
            out.closeEntry()
        }
    }
    return jar
}

private fun <T> lint(half: String? = null, block: (ToolHalf<LintSettings>) -> T): T =
    apart { withLint(half = half, block = block) }

class CompiledCopyTest {
    @TempDir
    lateinit var temporary: Path

    private val root by lazy { temporary.toRealPath() }
    private val checks by lazy { checksJar(root.resolve("checks.jar"), CopyChecks::class.java) }
    private val sources by lazy { root.resolve("app/src/main/kotlin") }
    private val own by lazy { sources.resolve("Own.kt") }
    private val uses by lazy { sources.resolve("Uses.kt") }

    @Test
    fun `lint resolves a call to the file's own function even when the jar's copy has different parameters`() {
        val copies = jar(root.resolve("copies.jar"))

        val (first, again) =
            lint { half ->
                half.lintMain(root, checks, own, OWN, classes = listOf(copies), environment = "jar") to
                    half.lintMain(root, checks, own, OWN, classes = listOf(copies), environment = "jar")
            }

        assertThat(told(first, RULE))
            .containsExactly(
                "14 probedOwn is read from source, marked false, with 1 parameters",
                "14 probedBare is read from source, marked true, with 1 parameters",
                "14 probedSame is read from source, marked false, with 0 parameters",
            )
        assertThat(told(again, RULE)).containsExactlyElementsIn(told(first, RULE))
        assertThat(listOf(first.reused, again.reused)).containsExactly(false, true).inOrder()
    }

    @Test
    fun `lint resolves a call to another source file even when a class directory has a compiled copy`() {
        val copies = directory(root.resolve("classes"))

        val here = lint { it.lintMain(root, checks, uses, USES, classes = listOf(copies), beside = mapOf(own to OWN)) }

        assertThat(told(here, RULE))
            .containsExactly(
                "8 probedOwn is read from source, marked false, with 1 parameters",
                "8 probedBare is read from source, marked true, with 1 parameters",
                "8 probedSame is read from source, marked false, with 0 parameters",
            )
    }

    @Test
    fun `lint hides a compiled copy that beat source and restores it for files analyzed without that source`() {
        val copies = directory(root.resolve("classes"))

        val (beside, alone, back) =
            lint { half ->
                half.lintMain(root, checks, uses, USES, classes = listOf(copies), beside = mapOf(own to OWN))
                val beside = half.lintMain(root, checks, uses, USES, classes = listOf(copies), beside = mapOf(own to OWN))
                val alone = half.lintMain(root, checks, uses, USES, classes = listOf(copies))
                Triple(beside, alone, half.lintMain(root, checks, uses, USES, classes = listOf(copies), beside = mapOf(own to OWN)))
            }

        assertThat(listOf(beside.reused, alone.reused, back.reused)).containsExactly(true, false, false).inOrder()
        assertThat(told(alone, RULE))
            .containsExactly(
                "8 probedOwn is read from a class, marked true, with 0 parameters",
                "8 probedBare is read from a class, marked false, with 0 parameters",
                "8 probedSame is read from a class, marked true, with 0 parameters",
            )
        assertThat(told(back, RULE)).containsExactlyElementsIn(told(beside, RULE))
        assertThat(told(back, RULE)).contains("8 probedOwn is read from source, marked false, with 1 parameters")
    }

    @Test
    fun `lint returns UNABLE and names the compiled copy that beat source when it cannot hide the copy`() {
        val copies = directory(root.resolve("classes"))

        val reply = lint(Blind::class.java.name) { it.lintMain(root, checks, own, OWN, classes = listOf(copies)) }

        assertThat(reply.outcome.toString()).isEqualTo("UNABLE")
        assertThat(reply.note)
            .isEqualTo(
                "lint read ${STALE.replace('.', '/')}/OwnKt, a compiled copy of app/src/main/kotlin/Own.kt, in place of the file, " +
                    "and it could not be kept from the classpath"
            )
        assertThat(reply.findings).isEmpty()
    }

    @Test
    fun `lint stops after three runs and names the compiled copy if it beats source every time`() {
        val copies = directory(root.resolve("classes"))
        System.clearProperty(UNHIDING_BUILT)

        val reply = lint(Unhiding::class.java.name) { it.lintMain(root, checks, own, OWN, classes = listOf(copies)) }

        assertThat(reply.outcome.toString()).isEqualTo("UNABLE")
        assertThat(reply.note).startsWith("lint read ${STALE.replace('.', '/')}/OwnKt, a compiled copy of app/src/main/kotlin/Own.kt")
        assertThat(Integer.getInteger(UNHIDING_BUILT)).isEqualTo(3)
    }

    @Test
    fun `lint resolves a compiled method's return type to a sibling source file over its compiled copy`() {
        val copies = directory(root.resolve("classes"))
        val held = sources.resolve("ProbedHeld.kt")
        val holds = sources.resolve("Holds.kt")

        val here = lint { it.lintMain(root, checks, holds, HOLDS, classes = listOf(copies), beside = mapOf(held to HELD)) }

        assertThat(here.reused).isFalse()
        assertThat(told(here, RULE))
            .containsExactly(
                "6 probedGive is read from a class, marked false, with 0 parameters",
                "6 probedMember is read from source, marked false, with 1 parameters",
            )
    }

    @Test
    fun `lint resolves a multifile function call to source even with a compiled copy in a class directory`() {
        val copies = directory(root.resolve("classes"))
        val named = sources.resolve("StepsNamed.kt")
        val other = sources.resolve("StepsOther.kt")

        val here = lint { it.lintMain(root, checks, named, NAMED, classes = listOf(copies), beside = mapOf(other to OTHER)) }

        assertThat(told(here, RULE))
            .containsExactly(
                "11 probedNamed is read from source, marked false, with 1 parameters",
                "11 probedOther is read from source, marked true, with 1 parameters",
            )
    }
}
