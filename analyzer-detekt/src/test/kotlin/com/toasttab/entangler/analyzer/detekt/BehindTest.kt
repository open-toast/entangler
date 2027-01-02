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

package com.toasttab.entangler.analyzer.detekt

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.Built
import com.toasttab.entangler.analyzer.api.Unbuilt
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val COMPILED = 1_700_000_000_000L
private const val TASK = ":lib:compileKotlin"

private const val DECLARING =
    """@file:Suppress("unused")

package lib

import java.util.UUID

/* fun commented() = 1 */
// fun remarked() = 1
private const val TEXT = ""${'"'}
fun quoted() = 1
""${'"'}

class Shape<T>(
    val sides: Int,
    private var name: String = "(",
    plain: Int
) : Base(),
    Marker {
    val area: Int = '{'.code

    @Deprecated("old")
    override fun measure(scale: Int): Int {
        val local = scale
        fun nested() = local
        return nested()
    }

    init {
        val started = 1
    }

    val lazily by lazy {
        val computed = 1
        computed
    }

    companion object {
        fun make(): Shape<Int> = Shape(1, "one", 2)
    }

    interface Drawn {
        fun draw()
    }

    constructor(other: Int) : this(other, "other", 0) {
        val built = other
    }
}

object Registry {
    var count = 0
        set(value) {
            val checked = value
            field = checked
        }
}

class Bare

fun <T> List<T>.second(): T = this[1]

fun made() =
    object : Marker {
        fun hidden() = 1
    }

fun interface Marker {
    fun mark()
}

typealias Sides = Int

data class Pair(val left: Int, val right: Int) { val sum = left + right }
"""

private val TEXT = { file: Path -> runCatching { file.readText() }.getOrNull() }

class BehindTest(
    @param:TempDir private val temporary: Path
) {
    private val root: Path = temporary.resolve("behind").createDirectories().toRealPath()
    private val sources = root.resolve("lib/src/main/kotlin")
    private val set = Unbuilt("lib", "classes", listOf(sources), TASK, "")
    private val built = listOf(Built(set, COMPILED, root))

    private fun file(relPath: String, text: String, written: Long, under: Path = root): Path =
        under.resolve(relPath).also {
            it.parent.createDirectories()
            it.writeText(text)
            Files.setLastModifiedTime(it, FileTime.fromMillis(written))
        }

    private fun unresolved(vararg names: String): List<String> =
        names.map { "Unresolved reference '$it'." }

    private fun told(content: String, errors: List<String>, files: List<Path>, sets: List<Built> = built): List<String?> =
        behind(root, content, errors, sets, files, TEXT).map { it.set.behind }

    @Test
    fun `collects top-level names, members and constructor properties but skips function bodies`() {
        val declared = declared(DECLARING)

        assertThat(declared.top).containsExactly("TEXT", "Shape", "Registry", "Bare", "second", "made", "Marker", "Sides", "Pair")
        assertThat(declared.all - declared.top)
            .containsExactly("sides", "name", "area", "measure", "lazily", "make", "Drawn", "draw", "count", "mark", "left", "right")
    }

    @Test
    fun `default lambdas in constructor parameters do not hide class members`() {
        val declared =
            declared(
                "class Held(\n    val action: () -> Unit = {},\n    made: () -> Int = {\n        val one = 1\n        one\n    }\n) {\n    fun member() = 1\n}\n"
            )

        assertThat(declared.top).containsExactly("Held")
        assertThat(declared.all).containsExactly("Held", "action", "member")
    }

    @Test
    fun `finds declarations in the same package, wildcard imports and along explicit import paths`() {
        val names = { file: Path -> declared(file.readText()).top }
        val tests = root.resolve("app/src/test/kotlin")
        val own = file("app/src/test/kotlin/app/UseTest.kt", "package app\n\nfun use() = 1\n", COMPILED)
        val beside = file("app/src/test/kotlin/app/Beside.kt", "package app\n\nfun beside() = 1\n", COMPILED)
        file("app/src/test/kotlin/app/Unused.kt", "package app\n\nfun unused() = 1\n", COMPILED)
        file("app/src/test/kotlin/app/notes.md", "beside", COMPILED)
        val imported = file("lib/src/main/kotlin/lib/Shapes.kt", "package lib\n\nclass Shape {\n    class Side\n}\n", COMPILED)
        file("lib/src/main/kotlin/lib/Others.kt", "package lib\n\nfun beside() = 1\n", COMPILED)
        val whole = file("lib/src/main/kotlin/lib/all/Whole.kt", "package lib.all\n\nfun whole() = 1\n", COMPILED)
        val first = file("lib/src/main/kotlin/one/First.kt", "package one\n\nfun first() = 1\n", COMPILED)
        val third = file("lib/src/main/kotlin/three/Third.kt", "package three\n\nfun third() = 1\n", COMPILED)
        val rooted = file("lib/src/main/kotlin/Rooted.kt", "fun rooted() = 1\n", COMPILED)
        val content =
            "package app\n\nimport lib.Shape.Side\nimport lib.all.*\nimport one.first\nimport two.second as other\nimport three.third\n\n" +
                "fun use() = beside() + whole() + rooted()\n"
        val roots = listOf(tests, sources, sources, root.resolve("absent/src/main/kotlin"))

        assertThat(declaring(own, content, roots, names)).containsExactly(beside, imported, whole, first, third).inOrder()
        assertThat(declaring(own, "fun use() = rooted()\n", roots, names)).containsExactly(rooted)
    }

    @Test
    fun `matches a declaration only in the package directory where the name is needed`() {
        val names = { file: Path -> declared(file.readText()).top }
        val shapes = file("lib/src/main/kotlin/lib/Shapes.kt", "package lib\n\nfun shape() = 1\n", COMPILED)
        val deep = file("lib/src/main/kotlin/lib/deep/Shapes.kt", "package lib.deep\n\nfun shape() = 1\n", COMPILED)
        val rooted = file("lib/src/main/kotlin/Rooted.kt", "fun use() = 1\n", COMPILED)
        val wanted = wanted("package app\n\nimport lib.shape\n\nfun use() = shape()\n")

        assertThat(wanted.declares(sources, shapes, names)).isTrue()
        assertThat(wanted.declares(sources, deep, names)).isFalse()
        assertThat(wanted.declares(sources, rooted, names)).isFalse()
        assertThat(wanted("fun use() = shape()\n").declares(sources, rooted, names)).isTrue()
    }

    @Test
    fun `treats a package as unknown if the compiler cannot resolve part of its name on the import line`() {
        val content = "package app\n\nimport fresh.pages.page\nimport other.page\n\nfun shown() = page()\n"
        val text = "package fresh.pages\n\nfun page() = 1\n"
        val fresh = 3 to "Unresolved reference 'fresh'."

        assertThat(unknownPackage(content, text, "page", listOf(fresh))).isEqualTo("fresh.pages")
        assertThat(unknownPackage(content, text, "page", listOf(3 to "Unresolved reference 'page'."))).isNull()
        assertThat(
            unknownPackage(content, text, "page", listOf(4 to "Unresolved reference 'other'.", 9 to "Unresolved reference 'fresh'."))
        ).isNull()
        assertThat(unknownPackage(content, "fun page() = 1\n", "page", listOf(fresh))).isNull()
    }

    @Test
    fun `treats missing class files as unresolved names but excludes private member access`() {
        val missing = "Check your module classpath for missing or conflicting dependencies."
        val errors =
            listOf(
                "Cannot access class 'lib.deep.Task'. $missing",
                "Cannot access 'lib.Mid' which is a supertype of 'lib.Book'. $missing",
                "Cannot access 'val title: String': it is private in 'lib/Task'.",
            )

        assertThat(unresolved(errors)).containsExactly("Task", "Mid").inOrder()
    }

    @Test
    fun `reads only files that declare the unresolved name outside function bodies`() {
        val member = file("lib/src/main/kotlin/lib/Shapes.kt", "package lib\n\nclass Shape {\n    fun area() = 1\n}\n", COMPILED)
        val local =
            file("lib/src/main/kotlin/lib/Local.kt", "package lib\n\nfun measure(): Int {\n    val area = 1\n    return area\n}\n", COMPILED)
        val other = file("lib/src/main/kotlin/lib/Other.kt", "package lib\n\nfun other() = 1\n", COMPILED)
        val files = listOf(member, local, other, member, root.resolve("lib/src/main/kotlin/lib/Gone.kt"))

        assertThat(declarers(unresolved("area"), files, TEXT)).containsExactly(member)
        assertThat(declarers(listOf("Return type mismatch."), files, TEXT)).isEmpty()
    }

    @Test
    fun `classes are stale if newer source declares an unresolved member or top-level name`() {
        val newer =
            file(
                "lib/src/main/kotlin/lib/Shapes.kt",
                "package lib\n\nclass Shape {\n    fun area() = 1\n}\n\nfun shape() = Shape()\n",
                COMPILED + 1
            )

        val sets = behind(root, "package app\n", unresolved("shape", "area", "missing"), built, listOf(newer, newer), TEXT)

        assertThat(sets.map { it.set }).containsExactly(set.copy(behind = "lib/src/main/kotlin/lib/Shapes.kt, which declares shape"))
        assertThat(sets.map { it.file to it.name }).containsExactly(newer to "shape")
        assertThat(
            told("package app\n", unresolved("area"), listOf(newer))
        ).containsExactly("lib/src/main/kotlin/lib/Shapes.kt, which declares area")
    }

    @Test
    fun `classes stay current for compiled files, unrelated names and files outside their source sets`() {
        val compiled = file("lib/src/main/kotlin/lib/Shapes.kt", "package lib\n\nfun shape() = 1\n", COMPILED)
        val unrelated = file("lib/src/main/kotlin/lib/Other.kt", "package lib\n\nfun other() = 1\n", COMPILED + 1)
        val outside = file("lib/src/test/kotlin/lib/Shapes.kt", "package lib\n\nfun shape() = 1\n", COMPILED + 1)
        val gone = root.resolve("lib/src/main/kotlin/lib/Gone.kt")
        val files = listOf(compiled, unrelated, outside, gone)

        assertThat(told("package app\n", unresolved("shape"), files)).isEmpty()
        assertThat(told("package app\n", listOf("Return type mismatch."), files)).isEmpty()
        assertThat(told("package app\n", unresolved("other"), files, emptyList())).isEmpty()
    }

    @Test
    fun `classes are stale if a file declares an explicitly imported name, regardless of file age`() {
        val moved =
            file(
                "lib/src/main/kotlin/lib/Shapes.kt",
                "package lib\n\nclass Shape {\n    fun area() = 1\n}\n\nfun shape() = Shape()\n",
                COMPILED - 1
            )
        val misplaced = file("lib/src/main/kotlin/lib/deep/Placed.kt", "package lib\n\nfun placed() = 1\n", COMPILED - 1)
        val rooted = file("lib/src/main/kotlin/Rooted.kt", "fun rooted() = 1\n", COMPILED - 1)
        val files = listOf(moved, misplaced, rooted)

        assertThat(
            told("package app\n\nimport lib.shape as made\n", unresolved("shape"), files)
        ).containsExactly("lib/src/main/kotlin/lib/Shapes.kt, which declares shape")
        assertThat(
            told("package app\n\nimport rooted\n", unresolved("rooted"), files)
        ).containsExactly("lib/src/main/kotlin/Rooted.kt, which declares rooted")
        assertThat(told("package app\n\nimport other.shape\nimport lib.*\n", unresolved("shape"), files)).isEmpty()
        assertThat(told("package app\n\nimport lib.Shape.area\nimport lib.area\n", unresolved("area"), files)).isEmpty()
        assertThat(told("package app\n\nimport lib.placed\nimport lib.deep.placed\n", unresolved("placed"), files)).isEmpty()
    }

    @Test
    fun `other checkout's classes are stale if newer source differs there, is missing or is newer there too`() {
        val other = temporary.resolve("behind-other").createDirectories().toRealPath()
        val lent = listOf(Built(set, COMPILED, other))
        val text = "package lib\n\nfun shape() = 1\n"
        val same = file("lib/src/main/kotlin/lib/Same.kt", text, COMPILED + 1)
        val changed = file("lib/src/main/kotlin/lib/Changed.kt", text, COMPILED + 1)
        val added = file("lib/src/main/kotlin/lib/Added.kt", text, COMPILED + 1)
        val both = file("lib/src/main/kotlin/lib/Both.kt", text, COMPILED + 1)
        file("lib/src/main/kotlin/lib/Same.kt", text, COMPILED, other)
        file("lib/src/main/kotlin/lib/Changed.kt", "package lib\n", COMPILED, other)
        file("lib/src/main/kotlin/lib/Both.kt", text, COMPILED + 1, other)

        assertThat(told("package app\n", unresolved("shape"), listOf(same), lent)).isEmpty()
        assertThat(
            told("package app\n", unresolved("shape"), listOf(changed), lent)
        ).containsExactly("lib/src/main/kotlin/lib/Changed.kt, which declares shape")
        assertThat(
            told("package app\n", unresolved("shape"), listOf(added), lent)
        ).containsExactly("lib/src/main/kotlin/lib/Added.kt, which declares shape")
        assertThat(
            told("package app\n", unresolved("shape"), listOf(both), lent)
        ).containsExactly("lib/src/main/kotlin/lib/Both.kt, which declares shape")
    }
}
