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

package com.toasttab.entangler.analyzer.api

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val USING =
    """package app.list

import app.util.modern
import app.util.Level as Urgency
import app.model.*
import java.util.UUID

class Screen {
    fun show(): Int = if (modern()) priority(HIGH) else Task().size
}
"""

class NamedTest {
    @TempDir
    lateinit var root: Path

    private val main get() = root.resolve("src/main/kotlin")
    private val tests get() = root.resolve("src/test/kotlin")

    private fun file(directory: Path, name: String, text: String): Path =
        directory.resolve(name).also {
            it.parent.createDirectories()
            it.writeText(text)
        }

    private fun found(own: Path, content: String): List<String> =
        named(own, content, listOf(main, tests)) { topLevelNames(it.readText()) }.map { root.relativize(it).toString() }

    @Test
    fun `prioritizes explicit imports over files in the same package or wildcard imports`() {
        val own = file(main, "app/list/Screen.kt", USING)
        file(main, "app/util/Versions.kt", "package app.util\n\nfun modern(): Boolean = true\n")
        file(main, "app/util/Levels.kt", "package app.util\n\nannotation class Level\n")
        file(main, "app/util/Unused.kt", "package app.util\n\nfun unused() = Unit\n")
        file(main, "app/list/Priorities.kt", "package app.list\n\nconst val HIGH = 1\n\nfun priority(level: Int): Int = level\n")
        file(main, "app/list/Other.kt", "package app.list\n\nclass Other\n")
        file(main, "app/model/Task.kt", "package app.model\n\nclass Task(val size: Int = 0)\n")
        file(main, "app/model/Unrelated.kt", "package app.model\n\nclass Unrelated\n")

        assertThat(found(own, USING))
            .containsExactly(
                "src/main/kotlin/app/util/Versions.kt",
                "src/main/kotlin/app/util/Levels.kt",
                "src/main/kotlin/app/list/Priorities.kt",
                "src/main/kotlin/app/model/Task.kt",
            )
            .inOrder()
    }

    @Test
    fun `tests include same-package main sources but exclude themselves`() {
        val content = "package app.list\n\nclass ScreenTest {\n    val screen = Screen()\n}\n"
        val own = file(tests, "app/list/ScreenTest.kt", content)
        file(main, "app/list/Screen.kt", "package app.list\n\nclass Screen\n")

        assertThat(found(own, content)).containsExactly("src/main/kotlin/app/list/Screen.kt")
    }

    @Test
    fun `returns top-level declaration names as used in source`() {
        val text =
            """
            package app

            import app.other.Thing

            @Retention(AnnotationRetention.SOURCE)
            annotation class Level

            data class Task(val title: String) {
                fun inner() = Unit
                val member = 1
            }

            fun interface Listener {
                fun heard()
            }

            internal object Registry

            typealias Tasks = List<Task>

            private const val LOW = 0

            val Task.short: String get() = title.take(3)

            @JvmName("named")
            inline fun <reified T : Any> Map<String, List<T>>.firstOf(key: String): T? = this[key]?.firstOrNull()

            fun android.view.Window.guard() = Unit

            suspend fun load(): Tasks = emptyList()
            """.trimIndent()

        assertThat(topLevelNames(text))
            .containsExactly("Level", "Task", "Listener", "Registry", "Tasks", "LOW", "short", "firstOf", "guard", "load")
    }

    @Test
    fun `ignores a function with an unclosed type parameter list`() {
        assertThat(topLevelNames("fun <T : Comparable<T> largest(items: List<T>): T = items.max()\n")).isEmpty()
        assertThat(topLevelNames("fun <T : Comparable<T>> largest(items: List<T>): T = items.max()\n")).containsExactly("largest")
    }
}
