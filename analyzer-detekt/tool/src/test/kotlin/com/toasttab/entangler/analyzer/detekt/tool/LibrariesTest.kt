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

package com.toasttab.entangler.analyzer.detekt.tool

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import com.toasttab.entangler.analyzer.detekt.settings.DetektCompiler
import com.toasttab.entangler.analyzer.detekt.settings.DetektSettings
import com.toasttab.entangler.analyzer.detekt.settings.UNRESOLVED_REFERENCE
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

private val STDLIB = Path.of(Unit::class.java.protectionDomain.codeSource.location.toURI()).toString()
private val TESTS = Path.of(LibrariesTest::class.java.protectionDomain.codeSource.location.toURI()).toString()
private const val OWN = "com.toasttab.entangler.analyzer.detekt.tool"

private val NAMING =
    """
    package app

    import java.util.Map.Absent
    import kotlin.io.path.*
    import kotlin.time.measureTime

    fun made(first: listOf, second: measureTime, third: Gone, fourth: readText): Int = 1
    """.trimIndent() + "\n"

private val EXTENDING =
    """
    package app

    open class Base {
        fun held(): Int = 1
    }

    class Mine : ArrayList<Int>() {
        val first: ensureCapacity? = null

        class Nested : Base() {
            val second: held? = null
            val third: ensureCapacity? = null
            val fourth: absent? = null
        }
    }
    """.trimIndent() + "\n"

private fun naming(base: Path, content: String, sought: Boolean): ToolRequest<DetektSettings> =
    ToolRequest(
        path = base.resolve("src/main/kotlin/app/File.kt").toString(),
        content = content,
        checkout = base.toString(),
        environment = "naming",
        limit = 4,
        settings =
        DetektSettings(
            full = true,
            errorsOnly = true,
            own = emptyList(),
            beside = emptyList(),
            configs = emptyList(),
            buildUponDefaultConfig = true,
            plugins = emptyList(),
            pluginsName = "",
            classpath = listOf(STDLIB),
            friends = emptyList(),
            jvmTarget = "21",
            compiler = DetektCompiler.PLAIN,
            baseline = null,
            sought = sought,
        ),
    )

class LibrariesTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `finds classes, Kotlin built-ins, functions, properties and type aliases in a jar package`() {
        val libraries = Libraries(listOf(STDLIB))
        val declared =
            listOf(
                "kotlin" to "Pair",
                "kotlin" to "Int",
                "kotlin" to "arrayOf",
                "kotlin.collections" to "List",
                "kotlin.collections" to "listOf",
                "kotlin.collections" to "indices",
                "kotlin.collections" to "ArrayList",
                "kotlin.io.path" to "readText",
            )
        val absent = listOf("kotlin" to "listOf", "kotlin.collections" to "Gone", "kotlin.absent" to "listOf", "" to "Pair")

        assertThat(declared.filter { (named, name) -> !libraries.declares(named, name) }).isEmpty()
        assertThat(absent.filter { (named, name) -> libraries.declares(named, name) }).isEmpty()
    }

    @Test
    fun `finds classes and declarations from files in the module marker in a class directory`() {
        val directory = temporary.resolve("lib")
        write(temporary.resolve("lib.jar"), directory, "Api" to "public class Api { }")
        val libraries = Libraries(listOf(directory.resolve("classes").toString(), TESTS, temporary.resolve("gone.jar").toString()))

        assertThat(libraries.declares("lib", "Api")).isTrue()
        assertThat(libraries.declares("lib", "Other")).isFalse()
        assertThat(libraries.declares(OWN, "LibrariesTest")).isTrue()
        assertThat(libraries.declares(OWN, "naming")).isTrue()
        assertThat(libraries.declares(OWN, "STDLIB")).isTrue()
        assertThat(libraries.declares(OWN, "named")).isFalse()
    }

    @Test
    fun `recognizes JDK classes on any classpath`() {
        val libraries = Libraries(emptyList())

        assertThat(libraries.declares("java.lang", "Thread")).isTrue()
        assertThat(libraries.declares("java.util", "ArrayList")).isTrue()
        assertThat(libraries.declares("java.lang", "Gone")).isFalse()
    }

    @Test
    fun `reports on request whether a library declares an unresolved name in scope`() {
        val replies = DetektTool().use { tool -> listOf(true, false).map { tool.analyze(naming(temporary, NAMING, it)) } }

        val unresolved = Regex(UNRESOLVED_REFERENCE)
        val named = { library: Boolean ->
            replies
                .first()
                .errors
                .filter { it.library == library }
                .mapNotNull { unresolved.find(it.message)?.groupValues?.get(1) }
        }
        assertThat(named(true)).containsExactly("listOf", "measureTime", "readText", "Absent")
        assertThat(named(false)).containsExactly("Gone")
        assertThat(replies.last().errors.map { it.library }).containsExactly(false, false, false, false, false)
    }

    @Test
    fun `an unresolved name inherited by an enclosing class counts as declared`() {
        val replies = DetektTool().use { tool -> listOf(true, false).map { tool.analyze(naming(temporary, EXTENDING, it)) } }

        val unresolved = Regex(UNRESOLVED_REFERENCE)
        val named = { reply: ToolReply, library: Boolean ->
            reply.errors.filter { it.library == library }.mapNotNull { unresolved.find(it.message)?.groupValues?.get(1) }
        }
        assertThat(named(replies.first(), true)).containsExactly("ensureCapacity", "held", "ensureCapacity")
        assertThat(named(replies.first(), false)).containsExactly("absent")
        assertThat(named(replies.last(), true)).isEmpty()
    }
}
