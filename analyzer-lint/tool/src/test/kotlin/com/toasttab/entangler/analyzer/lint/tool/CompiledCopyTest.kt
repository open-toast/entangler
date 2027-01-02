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
import com.toasttab.entangler.analyzer.api.Watched
import com.toasttab.entangler.analyzer.api.held
import com.toasttab.entangler.analyzer.api.tool.ToolHalf
import com.toasttab.entangler.analyzer.lint.settings.LintSettings
import com.toasttab.entangler.analyzer.lint.tool.copies.CopyChecks
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.w3c.dom.Element
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.io.path.copyTo
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.name
import kotlin.io.path.outputStream
import kotlin.io.path.readBytes
import kotlin.io.path.writeText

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

private val MARKED =
    """
    package $STALE

    annotation class Marked
    """.trimIndent() + "\n"

private val PLAIN =
    """
    package app

    fun plain(): Int =
        $STALE.ProbedGiver().probedGive().hashCode()
    """.trimIndent() + "\n"

private val IMPORTS =
    """
    package app

    import $STALE.probedSame

    fun same(): Int =
        probedSame()
    """.trimIndent() + "\n"

private val INVOKED =
    OWN +
        """

        operator fun String.invoke(): Int =
            probedOwn()
        """.trimIndent() + "\n"

private val INVOKES =
    """
    package app

    import $STALE.invoke

    fun invokes(): Int =
        "x"()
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

private fun built(half: ToolHalf<LintSettings>, root: Path, checks: Path, sources: Map<Path, String>): List<String> {
    val report = root.resolve("stock.xml")
    val listed = (sources.keys + root.resolve("app/src/main/kotlin/Marked.kt")).joinToString("\n") { "<src file=\"$it\"/>" }
    val descriptor =
        """
        <project incomplete="true">
        <root dir="$root"/>
        <module name="app" android="false" library="false" compute_source_roots="false">
        $listed
        <lint-checks jar="$checks"/>
        </module>
        </project>
        """.trimIndent()
    val project = root.resolve("stock-project.xml").also { it.writeText(descriptor) }
    (sources + (root.resolve("app/src/main/kotlin/Marked.kt") to MARKED)).forEach { (file, content) ->
        file.parent.createDirectories()
        file.writeText(content.replace(STALE, "fresh"))
    }
    val cache = root.resolve("stock-cache").createDirectories()
    val arguments = arrayOf("--project", "$project", "--xml", "$report", "--quiet", "--offline", "--fullpath", "--cache-dir", "$cache")
    val main = half.javaClass.classLoader.loadClass("com.android.tools.lint.Main")
    main.getMethod("run", Array<String>::class.java).invoke(main.getConstructor().newInstance(), arguments)
    val first = sources.keys.first().toString()
    val issues = DocumentBuilderFactory.newDefaultInstance().newDocumentBuilder().parse(report.toFile()).getElementsByTagName("issue")
    return (0 until issues.length)
        .map { issues.item(it) as Element }
        .filter { it.getAttribute("id") == RULE }
        .map { it to it.getElementsByTagName("location").item(0) as Element }
        .filter { (_, location) -> location.getAttribute("file") == first }
        .map { (issue, location) -> "${location.getAttribute("line")} ${issue.getAttribute("message")}" }
}

private fun <T> lint(half: String? = null, block: (ToolHalf<LintSettings>) -> T): T =
    withLint(half = half, block = block)

private fun onDisk(file: Path, text: String) {
    file.parent.createDirectories()
    file.writeText(text)
}

class CompiledCopyTest {
    @TempDir
    lateinit var temporary: Path

    private val root by lazy { temporary.toRealPath() }
    private val checks by lazy { checksJar(root.resolve("checks.jar"), CopyChecks::class.java) }
    private val sources by lazy { root.resolve("app/src/main/kotlin") }
    private val own by lazy { sources.resolve("Own.kt") }
    private val uses by lazy { sources.resolve("Uses.kt") }

    @Test
    fun `lint matches the build for a same-file call when the jar's copy has different parameters`() {
        val copies = jar(root.resolve("copies.jar"))

        val (first, again, build) =
            lint { half ->
                val first = half.lintMain(root, checks, own, OWN, classes = listOf(copies), environment = "jar")
                val again = half.lintMain(root, checks, own, OWN, classes = listOf(copies), environment = "jar")
                Triple(first, again, built(half, root, checks, mapOf(own to OWN)))
            }

        assertThat(told(first, RULE))
            .containsExactly(
                "14 probedOwn is read from source, marked false, with 1 parameters",
                "14 probedBare is read from source, marked true, with 1 parameters",
                "14 probedSame is read from source, marked false, with 0 parameters",
            )
        assertThat(told(first, RULE)).containsExactlyElementsIn(build)
        assertThat(told(again, RULE)).containsExactlyElementsIn(build)
        assertThat(listOf(first.reused, again.reused)).containsExactly(false, true).inOrder()
    }

    @Test
    fun `lint matches the build for a call to another source file also compiled in a class directory`() {
        val copies = directory(root.resolve("classes"))

        val (here, build) =
            lint { half ->
                half.lintMain(root, checks, uses, USES, classes = listOf(copies), beside = mapOf(own to OWN)) to
                    built(half, root, checks, mapOf(uses to USES, own to OWN))
            }

        assertThat(told(here, RULE))
            .containsExactly(
                "8 probedOwn is read from source, marked false, with 1 parameters",
                "8 probedBare is read from source, marked true, with 1 parameters",
                "8 probedSame is read from source, marked false, with 0 parameters",
            )
        assertThat(told(here, RULE)).containsExactlyElementsIn(build)
    }

    @Test
    fun `lint hides the winning copy and reuses one rebuilt environment with or without its source`() {
        val copies = directory(root.resolve("classes"))
        val plain = sources.resolve("Plain.kt")
        onDisk(own, OWN)
        System.clearProperty(COUNTING_BUILT)

        val (first, beside, alone, back) =
            lint(Counting::class.java.name) { half ->
                listOf(
                    half.lintMain(root, checks, uses, USES, classes = listOf(copies), beside = mapOf(own to OWN)),
                    half.lintMain(root, checks, uses, USES, classes = listOf(copies), beside = mapOf(own to OWN)),
                    half.lintMain(root, checks, plain, PLAIN, classes = listOf(copies)),
                    half.lintMain(root, checks, uses, USES, classes = listOf(copies), beside = mapOf(own to OWN)),
                )
            }

        assertThat(Integer.getInteger(COUNTING_BUILT)).isEqualTo(2)
        assertThat(listOf(first.reused, beside.reused, alone.reused, back.reused)).containsExactly(false, true, true, true).inOrder()
        assertThat(told(alone, RULE)).containsExactly("4 probedGive is read from a class, marked false, with 0 parameters")
        assertThat(told(back, RULE)).containsExactlyElementsIn(told(beside, RULE))
        assertThat(told(back, RULE)).contains("8 probedOwn is read from source, marked false, with 1 parameters")
    }

    @Test
    fun `lint shares one environment for files importing a declaration present in both source and bytecode`() {
        val copies = directory(root.resolve("classes"))
        val imports = sources.resolve("Imports.kt")
        val plain = sources.resolve("Plain.kt")
        System.clearProperty(COUNTING_BUILT)

        val (beside, alone, back) =
            lint(Counting::class.java.name) { half ->
                Triple(
                    half.lintMain(root, checks, imports, IMPORTS, classes = listOf(copies), beside = mapOf(own to OWN)),
                    half.lintMain(root, checks, plain, PLAIN, classes = listOf(copies)),
                    half.lintMain(root, checks, imports, IMPORTS, classes = listOf(copies), beside = mapOf(own to OWN)),
                )
            }

        assertThat(Integer.getInteger(COUNTING_BUILT)).isEqualTo(1)
        assertThat(listOf(beside.reused, alone.reused, back.reused)).containsExactly(false, true, true).inOrder()
        assertThat(told(beside, RULE)).containsExactly("6 probedSame is read from source, marked false, with 0 parameters")
        assertThat(told(back, RULE)).containsExactlyElementsIn(told(beside, RULE))
    }

    @Test
    fun `loads a hidden copy's source from disk if it was omitted from the caller's inputs`() {
        val copies = directory(root.resolve("classes"))
        onDisk(own, OWN)

        val alone =
            lint { half ->
                half.lintMain(root, checks, uses, USES, classes = listOf(copies), beside = mapOf(own to OWN))
                half.lintMain(root, checks, uses, USES, classes = listOf(copies))
            }

        assertThat(alone.reused).isTrue()
        assertThat(told(alone, RULE))
            .containsExactly(
                "8 probedOwn is read from source, marked false, with 1 parameters",
                "8 probedBare is read from source, marked true, with 1 parameters",
                "8 probedSame is read from source, marked false, with 0 parameters",
            )
    }

    @Test
    fun `loads a hidden copy's source from disk for an implicit invoke call`() {
        val copies = directory(root.resolve("classes"))
        val invokes = sources.resolve("Invokes.kt")
        onDisk(own, INVOKED)

        val alone =
            lint { half ->
                half.lintMain(root, checks, uses, USES, classes = listOf(copies), beside = mapOf(own to INVOKED))
                half.lintMain(root, checks, invokes, INVOKES, classes = listOf(copies))
            }

        assertThat(alone.reused).isTrue()
        assertThat(told(alone, RULE)).containsExactly("6 invoke is read from source, marked false, with 1 parameters")
    }

    @Test
    fun `reads a hidden copy's source from disk when its directory differs from its package`() {
        val copies = directory(root.resolve("classes"))
        val misplaced = sources.resolve("misplaced/Own.kt")
        onDisk(misplaced, OWN)

        val alone =
            lint { half ->
                half.lintMain(root, checks, uses, USES, classes = listOf(copies), beside = mapOf(misplaced to OWN))
                half.lintMain(root, checks, uses, USES, classes = listOf(copies))
            }

        assertThat(alone.reused).isTrue()
        assertThat(told(alone, RULE)).contains("8 probedOwn is read from source, marked false, with 1 parameters")
    }

    @Test
    fun `reads a previous target from its checkout path after hiding its compiled copy`() {
        val copies = directory(root.resolve("classes"))
        val shadow = root.resolve("shadow/Own.kt")
        onDisk(own, OWN)

        val alone =
            lint { half ->
                half.lintMain(root, checks, shadow, OWN, classes = listOf(copies), origin = own)
                shadow.deleteExisting()
                half.lintMain(root, checks, uses, USES, classes = listOf(copies))
            }

        assertThat(alone.reused).isTrue()
        assertThat(told(alone, RULE)).contains("8 probedOwn is read from source, marked false, with 1 parameters")
    }

    @Test
    fun `skips the file and explains why if a hidden copy's source is unreadable`() {
        val copies = directory(root.resolve("classes"))

        val alone =
            lint { half ->
                half.lintMain(root, checks, uses, USES, classes = listOf(copies), beside = mapOf(own to OWN))
                half.lintMain(root, checks, uses, USES, classes = listOf(copies))
            }

        assertThat(alone.outcome.toString()).isEqualTo("UNABLE")
        assertThat(alone.note)
            .isEqualTo(
                "lint skipped the file: the stale class ${STALE.replace('.', '/')}/OwnKt is hidden, " +
                    "and its source app/src/main/kotlin/Own.kt could not be read"
            )
        assertThat(alone.findings).isEmpty()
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
    fun `lint matches the build for a multifile function call with a compiled copy in a class directory`() {
        val copies = directory(root.resolve("classes"))
        val named = sources.resolve("StepsNamed.kt")
        val other = sources.resolve("StepsOther.kt")

        val (here, build) =
            lint { half ->
                half.lintMain(root, checks, named, NAMED, classes = listOf(copies), beside = mapOf(other to OTHER)) to
                    built(half, root, checks, mapOf(named to NAMED, other to OTHER))
            }

        assertThat(told(here, RULE))
            .containsExactly(
                "11 probedNamed is read from source, marked false, with 1 parameters",
                "11 probedOther is read from source, marked true, with 1 parameters",
            )
        assertThat(told(here, RULE)).containsExactlyElementsIn(build)
    }

    @Test
    fun `lint's class loader can be collected after it closes following a retry with a compiled copy hidden`() {
        val copies = directory(root.resolve("classes"))
        val made = mutableListOf<Watched>()

        val told =
            withLint({ URLClassLoader(it, SharedParent()).also { loader -> made += Watched(loader) } }) { half ->
                told(half.lintMain(root, checks, uses, USES, classes = listOf(copies), beside = mapOf(own to OWN)), RULE).map { "" + it }
            }

        assertThat(told).contains("8 probedOwn is read from source, marked false, with 1 parameters")
        assertThat(held(temporary, made)).isEmpty()
    }
}
