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
import com.toasttab.entangler.analyzer.detekt.settings.DetektSource
import com.toasttab.entangler.analyzer.detekt.settings.compiledAs
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.io.path.writeText

private val library = Path.of(Unit::class.java.protectionDomain.codeSource.location.toURI()).toString()

private const val BOOK = "package lib\n\nclass Book : Mid() {\n    fun pages(): Int = 3\n}\n"
private val shelved =
    listOf(
        "lib/Base.kt" to "package lib\n\nopen class Base {\n    fun based(): Int = 1\n}\n",
        "lib/Mid.kt" to "package lib\n\nopen class Mid : Base()\n",
        "lib/Book.kt" to BOOK,
        "lib/Title.kt" to "package lib\n\nclass Title : CharSequence by \"t\"\n",
        "lib/Shelf.kt" to "package lib\n\nclass Shelf {\n    fun first(): Book = Book()\n\n    fun title(): Title = Title()\n}\n",
        "lib/Labels.kt" to "package lib\n\nfun label(): String = \"l\"\n",
    )

private val titled =
    listOf(
        "lib/my-utils.kt" to "package lib\n\nfun dashed(): Int = 1\n",
        "lib/1st.kt" to "package lib\n\nfun first(): Int = 1\n",
        "lib/lower.kt" to "package lib\n\nclass Upper {\n    class Inner\n}\n\nfun lower(): Int = 1\n",
        "lib/Given.kt" to "@file:JvmName(\"Steps\")\n\npackage lib\n\nfun given(): Int = 1\n",
        "lib/Part.kt" to "@file:JvmName(\"Parts\")\n@file:JvmMultifileClass\n\npackage lib\n\nfun part(): Int = 1\n",
        "Rootless.kt" to "fun rootless(): Int = 1\n",
    )

private fun compiled(work: Path, into: String, files: List<Pair<String, String>>): Path {
    val written =
        files.map { (name, content) ->
            work.resolve("$into-src/$name").also { it.parent.createDirectories() }.also { it.writeText(content) }
        }
    val directory = work.resolve(into)
    val arguments = listOf("-d", directory.toString(), "-no-stdlib", "-cp", library, "-module-name", into) + written.map { it.toString() }
    check(K2JVMCompiler().exec(System.err, *arguments.toTypedArray()) == ExitCode.OK)
    return directory
}

private class CompiledShelf(
    val work: Path
) {
    val classes: Path by lazy { compiled(work, "classes", shelved) }
    val config: Path by lazy { work.resolve("detekt.yml").also { it.writeText("") } }
}

private lateinit var compiled: CompiledShelf

private fun asked(content: String, withheld: List<String>, beside: List<DetektSource> = emptyList()): ToolRequest<DetektSettings> =
    ToolRequest(
        path = compiled.work.resolve("app/src/main/kotlin/app/Reader.kt").toString(),
        content = "package app\n\n$content\n",
        checkout = compiled.work.toString(),
        environment = "withheld",
        limit = 4,
        settings =
        DetektSettings(
            full = true,
            errorsOnly = false,
            own = emptyList(),
            beside = beside,
            configs = listOf(compiled.config.toString()),
            buildUponDefaultConfig = true,
            plugins = emptyList(),
            pluginsName = "none",
            classpath = listOf(compiled.classes.toString(), library),
            friends = emptyList(),
            jvmTarget = "21",
            compiler = DetektCompiler.PLAIN,
            baseline = null,
            sought = false,
            withheld = withheld,
        ),
    )

private fun kinds(reply: ToolReply): List<String> =
    reply.errors.map { "${it.kind} ${it.message.substringBefore(". Check")}" }.distinct()

private const val MEMBER = "import lib.Shelf\n\nfun read(shelf: Shelf): Int = shelf.first().pages()"
private val resting =
    listOf(
        Triple("import lib.Book\n\nfun read(book: Book): Int = book.pages()", "lib/Book", "UNRESOLVED_REFERENCE Unresolved reference 'Book'."),
        Triple(MEMBER, "lib/Book", "MISSING_DEPENDENCY_CLASS Cannot access class 'lib.Book'"),
        Triple(
            "import lib.Book\n\nfun read(book: Book): Int = book.based()",
            "lib/Mid",
            "MISSING_DEPENDENCY_SUPERCLASS Cannot access 'lib.Mid' which is a supertype of 'lib.Book'",
        ),
        Triple(
            "import lib.Book\n\nfun read(book: Book): Int = book.pages()",
            "lib/Mid",
            "MISSING_DEPENDENCY_SUPERCLASS Cannot access 'lib.Mid' which is a supertype of 'lib.Book'",
        ),
        Triple(
            "import lib.Shelf\n\nfun read(shelf: Shelf): CharSequence = shelf.title()",
            "lib/Title",
            "MISSING_DEPENDENCY_CLASS Cannot access class 'lib.Title'",
        ),
        Triple(
            "import lib.Shelf\n\nfun read(shelf: Shelf) {\n    println(shelf.title())\n}",
            "lib/Title",
            "MISSING_DEPENDENCY_CLASS Cannot access class 'lib.Title'",
        ),
        Triple("import lib.label\n\nfun read(): String = label()", "lib/LabelsKt", "UNRESOLVED_REFERENCE Unresolved reference 'label'."),
    )

class WithheldTest {
    @Test
    fun `reports withheld classes used directly or through members, supertypes or return types`() {
        DetektTool().use { tool ->
            val kept = resting.map { (content, withheld, _) -> kinds(tool.analyze(asked(content, listOf(withheld)))) }
            val given = resting.flatMap { (content, _, _) -> kinds(tool.analyze(asked(content, emptyList()))) }

            kept.zip(resting).forEach { (told, case) -> assertThat(told).contains(case.third) }
            assertThat(given).isEmpty()
        }
    }

    @Test
    fun `hiding an unused class leaves compilation unchanged`() {
        val unused = "import lib.Shelf\n\nfun read(shelf: Shelf): Int = shelf.hashCode()"
        val passed = "import lib.Book\n\nfun read(book: Book): Book = book"
        DetektTool().use { tool ->
            val replies = listOf(tool.analyze(asked(unused, listOf("lib/Title"))), tool.analyze(asked(passed, listOf("lib/Mid"))))

            assertThat(replies.flatMap(::kinds)).isEmpty()
        }
    }

    @Test
    fun `uses the source declaration when its compiled class is hidden`() {
        val beside = listOf(DetektSource("lib/src/main/kotlin/lib/Book.kt", BOOK.replace("Int = 3", "Long = 3")))
        DetektTool().use { tool ->
            val reply = tool.analyze(asked(MEMBER, listOf("lib/Book"), beside))

            assertThat(kinds(reply)).containsExactly("RETURN_TYPE_MISMATCH Return type mismatch: expected 'Int', actual 'Long'.")
        }
    }

    @Test
    fun `predicted classes match compiler output across file names and explicit JVM names`() {
        val made = compiled(shared, "titled", titled)
        val expected =
            titled.flatMap { (name, content) ->
                compiledAs(name, content, setOf("Upper").filter { "class $it" in content }.toSet())
            }

        val found =
            Files.walk(made).use { files ->
                files
                    .filter { it.isRegularFile() && it.extension == "class" }
                    .map { made.relativize(it).joinToString("/").removeSuffix(".class").substringBefore('$') }
                    .toList()
                    .distinct()
            }

        assertThat(found).containsExactlyElementsIn(expected)
    }

    companion object {
        @JvmStatic
        @TempDir
        lateinit var shared: Path

        @JvmStatic
        @BeforeAll
        fun compile() {
            compiled = CompiledShelf(shared)
        }
    }
}
