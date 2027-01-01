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
import com.toasttab.entangler.analyzer.lint.tool.resolved.ResolvingChecks
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.w3c.dom.Element
import java.nio.file.Path
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private val NAMES =
    """
    class ProbedClass(val probedGiven: Int) {
        val probedProperty = 1

        fun probedMember(probedParameter: Int): Int {
            val probedLocal = probedParameter + probedProperty + probedGiven
            fun probedInner(): Int = probedLocal
            return probedInner() + probedTop()
        }
    }

    fun probedTop(): Int = ProbedClass(1).probedMember(2)
    """.trimIndent() + "\n"

private val CLASSES =
    """
    interface ProbedShape {
        fun sides(): Int = 0
    }

    open class ProbedBase : Runnable {
        override fun run() = Unit
    }

    open class ProbedMiddle : ProbedBase()

    class ProbedLeaf : ProbedMiddle()

    fun probedTop(): Int = 1
    """.trimIndent() + "\n"

private val PART =
    """
    @file:JvmMultifileClass
    @file:JvmName("Probes")

    fun probedTop(): Int = 1

    fun probedUse(): Int = probedTop()
    """.trimIndent() + "\n"

private val CALLER =
    """
    class ProbedCaller {
        fun call(): Int = probedTop()
    }
    """.trimIndent() + "\n"

private fun reported(report: Path, rule: String): List<String> {
    val issues = DocumentBuilderFactory.newDefaultInstance().newDocumentBuilder().parse(report.toFile()).getElementsByTagName("issue")
    return (0 until issues.length)
        .map { issues.item(it) as Element }
        .filter { it.getAttribute("id") == rule }
        .map { "${(it.getElementsByTagName("location").item(0) as Element).getAttribute("line")} ${it.getAttribute("message")}" }
}

private fun onDisk(half: ToolHalf<LintSettings>, root: Path, checks: Path, file: Path, content: String, rule: String): List<String> {
    val report = root.resolve("stock.xml")
    val descriptor =
        """
        <project incomplete="true">
        <root dir="$root"/>
        <module name="app" android="false" library="false" compute_source_roots="false">
        <src file="$file"/>
        <lint-checks jar="$checks"/>
        </module>
        </project>
        """.trimIndent()
    val project = root.resolve("stock-project.xml").also { it.writeText(descriptor) }
    file.parent.createDirectories()
    file.writeText(content)
    val cache = root.resolve("stock-cache").createDirectories()
    val arguments = arrayOf("--project", "$project", "--xml", "$report", "--quiet", "--offline", "--fullpath", "--cache-dir", "$cache")
    val main = half.javaClass.classLoader.loadClass("com.android.tools.lint.Main")
    main.getMethod("run", Array<String>::class.java).invoke(main.getConstructor().newInstance(), arguments)
    return reported(report, rule)
}

class InMemoryFileTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `references in memory resolve to the same Java declarations as on disk`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), ResolvingChecks::class.java)
        val file = root.resolve("app/src/main/kotlin/Probed.kt")

        val (inMemory, onDisk) =
            withLint { half ->
                told(half.lintMain(root, checks, file, NAMES), "ResolvesNames") to onDisk(half, root, checks, file, NAMES, "ResolvesNames")
            }

        assertThat(inMemory)
            .containsExactly(
                "5 probedParameter is a parameter",
                "5 probedProperty is a method",
                "5 probedGiven is a parameter",
                "6 probedLocal is a local variable",
                "7 probedInner() is a method",
                "7 probedTop() is a method",
                "11 ProbedClass is a class",
                "11 ProbedClass() is a constructor",
                "11 probedMember() is a method",
            )
        assertThat(inMemory).containsExactlyElementsIn(onDisk)
    }

    @Test
    fun `finds an in-memory class by name, follows its supertypes and lists classes in its package`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), ResolvingChecks::class.java)
        val file = root.resolve("app/src/main/kotlin/Probed.kt")

        val (inMemory, onDisk) =
            withLint { half ->
                told(half.lintMain(root, checks, file, CLASSES), "FollowsSupertypes") to
                    onDisk(half, root, checks, file, CLASSES, "FollowsSupertypes")
            }

        assertThat(inMemory)
            .containsExactly(
                "1 ProbedShape > Object, runs false, defaults true, beside [ProbedBase, ProbedKt, ProbedLeaf, ProbedMiddle]",
                "5 ProbedBase > Object, runs true, defaults false, beside [ProbedKt, ProbedLeaf, ProbedMiddle, ProbedShape]",
                "9 ProbedMiddle > ProbedBase > Object, runs true, defaults false, beside [ProbedBase, ProbedKt, ProbedLeaf, ProbedShape]",
                "11 ProbedLeaf > ProbedMiddle > ProbedBase > Object, runs true, defaults false, beside [ProbedBase, ProbedKt, ProbedMiddle, ProbedShape]",
            )
        assertThat(inMemory).containsExactlyElementsIn(onDisk)
    }

    @Test
    fun `lint sees the same top-level method in a multifile part in memory and on disk`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), ResolvingChecks::class.java)
        val file = root.resolve("app/src/main/kotlin/Part.kt")

        val (inMemory, onDisk) =
            apart {
                withLint { half ->
                    told(half.lintMain(root, checks, file, PART), "ResolvesNames") to onDisk(half, root, checks, file, PART, "ResolvesNames")
                }
            }

        assertThat(inMemory).containsExactly("6 probedTop() is a method")
        assertThat(inMemory).containsExactlyElementsIn(onDisk)
    }

    @Test
    fun `a call to a function in another multifile part resolves to its Java method`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), ResolvingChecks::class.java)
        val file = root.resolve("app/src/main/kotlin/Caller.kt")
        val part = root.resolve("app/src/main/kotlin/Part.kt")

        val (beside, again) =
            apart {
                withLint { half ->
                    told(half.lintMain(root, checks, file, CALLER, beside = mapOf(part to PART)), "ResolvesNames") to
                        told(half.lintMain(root, checks, file, CALLER, beside = mapOf(part to PART)), "ResolvesNames")
                }
            }

        assertThat(beside).containsExactly("2 probedTop() is a method")
        assertThat(again).containsExactlyElementsIn(beside)
    }
}
