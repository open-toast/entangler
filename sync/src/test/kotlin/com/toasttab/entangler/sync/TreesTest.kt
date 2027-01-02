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

package com.toasttab.entangler.sync

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.util.concurrent.Callable

class TreesTest(
    @TempDir temporary: Path
) {
    private val checkout = Checkout(temporary)
    private val project = checkout.project
    private val reader = checkout.reader()

    private fun paths(held: Any?): List<Any?> =
        reader.trees(held).map { it["path"] }

    @Test
    fun `reads a file tree's directory and include and exclude patterns`() {
        val tree = project.fileTree("src") { it.include("**/*.kt").exclude("**/generated/**") }

        assertThat(reader.trees(tree)).containsExactly(
            mapOf(
                "path" to "src",
                "includes" to listOf("**/*.kt"),
                "excludes" to listOf("**/generated/**")
            )
        )
        assertThat(reader.trees(project.fileTree("src"))).containsExactly(mapOf("path" to "src"))
    }

    @Test
    fun `lists each directory in a source directory set`() {
        val sources = project.objects.sourceDirectorySet("main", "main")
        sources.srcDirs("src/main/kotlin", "src/main/java")

        assertThat(reader.trees(sources)).containsExactly(mapOf("path" to "src/main/kotlin"), mapOf("path" to "src/main/java"))
    }

    @Test
    fun `keeps patterns from both the source directory set and its filter`() {
        val sources = project.objects.sourceDirectorySet("main", "main")
        sources.srcDirs("src/main/kotlin")
        sources.exclude("**/generated/**")
        sources.filter.include("**/*.kt").exclude("**/scratch/**")

        assertThat(reader.trees(sources)).containsExactly(
            mapOf(
                "path" to "src/main/kotlin",
                "includes" to listOf("**/*.kt"),
                "excludes" to listOf("**/generated/**", "**/scratch/**")
            )
        )
    }

    @Test
    fun `marks a tree inexact when patterns can't express its filters`() {
        val twice = project.objects.sourceDirectorySet("main", "main")
        twice.srcDirs("src/main/kotlin")
        twice.include("**/api/**")
        twice.filter.include("**/*.kt")
        val tested = project.fileTree("src") { it.include { element -> element.name.startsWith("A") } }

        assertThat(reader.trees(twice)).containsExactly(mapOf("path" to "src/main/kotlin", "includes" to listOf("**/api/**"), "inexact" to true))
        assertThat(reader.trees(tested)).containsExactly(mapOf("path" to "src", "inexact" to true))
    }

    @Test
    fun `reads the original inputs of a file collection`() {
        val built = project.files("a.txt", File(checkout.root, "b.txt"), checkout.root.toPath().resolve("c.txt"), listOf("d.txt", "e.txt"))
        built.from(project.layout.projectDirectory.file("f.txt"), project.provider { "g.txt" }, project.fileTree("h"))

        assertThat(paths(built)).containsExactly("a.txt", "b.txt", "c.txt", "d.txt", "e.txt", "f.txt", "g.txt", "h").inOrder()
    }

    @Test
    fun `reads joined collections separately to preserve each tree's patterns`() {
        val joined = project.fileTree("src") { it.include("*.kt") } + project.files("notes.txt")

        assertThat(reader.trees(joined))
            .containsExactly(mapOf("path" to "src", "includes" to listOf("*.kt")), mapOf("path" to "notes.txt"))
            .inOrder()
    }

    @Test
    fun `falls back to files when a collection hides its inputs`() {
        checkout.file("kept/a.txt")
        checkout.file("kept/b.md")
        val filtered = project.files("kept/a.txt", "kept/b.md").filter { it.name.endsWith(".txt") }

        assertThat(paths(filtered)).containsExactly("kept/a.txt")
    }

    @Test
    fun `marks files discovered during configuration as listed but leaves explicit paths unmarked`() {
        checkout.file("kept/a.txt")
        checkout.file("kept/b.md")
        val filtered = project.files("kept/a.txt", "kept/b.md").filter { it.name.endsWith(".txt") }
        val matched = project.fileTree("kept").matching { it.include("*.md") }
        val walked = project.provider { listOf(project.file("kept/a.txt")) }
        val called = Callable { arrayOf("kept/b.md") }
        val named = listOf(project.provider { "one.txt" }, listOf("two.txt"), project.file("three.txt"))

        assertThat(reader.trees(filtered)).containsExactly(mapOf("path" to "kept/a.txt", "listed" to true))
        assertThat(reader.trees(matched)).containsExactly(mapOf("path" to "kept/b.md", "listed" to true))
        assertThat(reader.trees(project.files(walked, called)))
            .containsExactly(mapOf("path" to "kept/a.txt", "listed" to true), mapOf("path" to "kept/b.md", "listed" to true))
            .inOrder()
        assertThat(reader.trees(named))
            .containsExactly(mapOf("path" to "one.txt"), mapOf("path" to "two.txt"), mapOf("path" to "three.txt"))
            .inOrder()
    }

    @Test
    fun `skips empty or failing providers and inputs that don't name a file`() {
        val held = listOf(project.provider<String> { null }, project.provider<String> { error("not known yet") }, 42, null)

        assertThat(reader.trees(held)).isEmpty()
    }

    @Test
    fun `deduplicates directories and uses absolute paths for files outside the checkout`() {
        val outside = File(checkout.root.parentFile, "elsewhere.txt")

        assertThat(paths(listOf("src", project.file("src"), outside))).containsExactly("src", outside.canonicalPath).inOrder()
        assertThat(paths(checkout.root)).containsExactly("")
    }
}
