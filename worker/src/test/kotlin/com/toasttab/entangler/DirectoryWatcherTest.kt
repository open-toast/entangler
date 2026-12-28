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

package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import kotlin.io.path.createDirectories
import kotlin.io.path.name
import kotlin.io.path.writeText

private val NOTHING: Path = Path.of("/")

@Timeout(120)
class DirectoryWatcherTest {
    private val base = Files.createTempDirectory("watched").toRealPath()
    private val failures = mutableListOf<String>()
    private val watcher = DirectoryWatcher(FileSystems.getDefault().newWatchService(), true) { what, _ -> failures += what }
    private val told = LinkedBlockingQueue<Path>()
    private val watch = watcher.watch({ it.name == "skipped" }) { told.put(it ?: NOTHING) }

    @AfterEach
    fun close() {
        watcher.close()
        base.toFile().deleteRecursively()
    }

    private fun awaited(entry: Path): Path {
        while (true) {
            val next = told.take()
            if (next == entry) {
                return next
            }
        }
    }

    @Test
    fun `reports new entries in a watched directory`() {
        val directory = base.resolve("flat").createDirectories()
        val whole = watch.cover(listOf(directory, base.resolve("absent")), emptyList())

        directory.resolve("a.txt").writeText("a")

        assertThat(whole).isTrue()
        assertThat(awaited(directory.resolve("a.txt"))).isEqualTo(directory.resolve("a.txt"))
        assertThat(failures).isEmpty()
    }

    @Test
    fun `starts watching new directories under a watched tree`() {
        val tree = base.resolve("tree")
        tree.resolve("deep/er").createDirectories()
        tree.resolve("skipped/in").createDirectories()
        watch.cover(emptyList(), listOf(tree))
        val before = watcher.size

        val added = tree.resolve("deep/added").createDirectories()
        awaited(added)
        added.resolve("b.txt").writeText("b")

        assertThat(before).isEqualTo(3)
        assertThat(awaited(added.resolve("b.txt"))).isEqualTo(added.resolve("b.txt"))
        assertThat(watcher.size).isEqualTo(4)
    }

    @Test
    fun `without trees, watches only the listed directories and reports incomplete coverage`() {
        val tree = base.resolve("tree")
        tree.resolve("deep").createDirectories()
        val flat = DirectoryWatcher(FileSystems.getDefault().newWatchService(), false) { what, _ -> failures += what }

        val whole = flat.watch({ false }) {}.cover(listOf(base), listOf(tree))
        val absent = flat.watch({ false }) {}.cover(listOf(base), listOf(base.resolve("absent")))

        assertThat(whole).isFalse()
        assertThat(absent).isTrue()
        assertThat(flat.size).isEqualTo(1)
        flat.close()
    }

    @Test
    fun `registers overlapping watches once and keeps the directory until the last watch ends`() {
        val directory = base.resolve("shared").createDirectories()
        val other = watcher.watch({ false }) {}
        watch.cover(listOf(directory), emptyList())
        other.cover(listOf(directory, base), emptyList())
        val both = watcher.size

        watch.close()
        val one = watcher.size
        other.cover(listOf(base), emptyList())
        val moved = watcher.size
        other.close()

        assertThat(listOf(both, one, moved, watcher.size)).containsExactly(2, 2, 1, 0).inOrder()
    }
}
