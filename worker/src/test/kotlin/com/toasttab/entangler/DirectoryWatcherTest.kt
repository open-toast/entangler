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
import org.junit.jupiter.api.io.TempDir
import java.nio.file.FileSystems
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.name
import kotlin.io.path.writeText

private val NOTHING: Path = Path.of("/")

@Timeout(120)
class DirectoryWatcherTest(
    @TempDir temporary: Path
) {
    private val base = temporary.resolve("watched").createDirectories().toRealPath()
    private val failures = mutableListOf<String>()
    private val watcher = DirectoryWatcher(FileSystems.getDefault().newWatchService(), true) { what, _ -> failures += what }
    private val told = LinkedBlockingQueue<Path>()
    private val watch = watcher.watch({ it.name == "skipped" }) { told.put(it ?: NOTHING) }

    @AfterEach
    fun close() {
        watcher.close()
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

    @Test
    fun `reports a deleted directory as changed and stops watching it`() {
        val directory = base.resolve("doomed").createDirectories()
        watch.cover(listOf(directory), emptyList())

        directory.deleteExisting()

        assertThat(awaited(directory)).isEqualTo(directory)
        assertThat(watcher.size).isEqualTo(0)
    }

    @Test
    fun `reports a failed change check as lost changes and delivers the next change`() {
        val tree = base.resolve("tree").createDirectories()
        val unreadable = { directory: Path ->
            check(directory.name != "unreadable") { "cannot be read" }
            false
        }
        val fragile = watcher.watch(unreadable) { told.put(it ?: NOTHING) }
        fragile.cover(emptyList(), listOf(tree))

        tree.resolve("unreadable").createDirectories()
        awaited(NOTHING)
        tree.resolve("c.txt").writeText("c")

        assertThat(awaited(tree.resolve("c.txt"))).isEqualTo(tree.resolve("c.txt"))
        assertThat(failures).containsExactly("watch of $tree")
    }

    @Test
    fun `logs why the watch thread exited, warns all readers of lost changes and reports partial coverage`() {
        val directory = base.resolve("flat").createDirectories()
        val failing = watcher.watch({ false }) { throw LinkageError("no such class") }
        failing.cover(listOf(directory), emptyList())
        val before = watch.cover(listOf(directory), emptyList())

        directory.resolve("a.txt").writeText("a")
        awaited(NOTHING)
        val after = watch.cover(listOf(directory), emptyList())

        assertThat(before).isTrue()
        assertThat(after).isFalse()
        assertThat(failures).containsExactly("watch, which has ended and watches nothing from now on")
    }

    @Test
    fun `reports a reader's failure and still notifies the other readers of the change`() {
        val directory = base.resolve("read").createDirectories()
        watcher.watch({ false }) { error("reader broke") }.cover(listOf(directory), emptyList())
        watch.cover(listOf(directory), emptyList())

        directory.resolve("a.txt").writeText("a")
        awaited(directory.resolve("a.txt"))
        directory.resolve("b.txt").writeText("b")
        awaited(directory.resolve("b.txt"))

        assertThat(failures).contains("watch of $directory")
    }

    @Test
    fun `reports unreadable directories and marks watch coverage as incomplete`() {
        val tree = base.resolve("tree")
        val locked = tree.resolve("locked").createDirectories()
        locked.toFile().setReadable(false)
        try {
            val walked = watch.cover(emptyList(), listOf(tree))
            val registered = watch.cover(listOf(locked), emptyList())

            assertThat(walked).isFalse()
            assertThat(registered).isFalse()
            assertThat(failures).containsExactly("watch of $locked")
            assertThat(watcher.size).isEqualTo(0)
        } finally {
            locked.toFile().setReadable(true)
        }
    }

    @Test
    fun `a missing tree counts as covered but a disabled watcher reports no coverage`() {
        val whole = watch.cover(emptyList(), listOf(base.resolve("absent")))
        val unwatched = Unwatched.watch({ false }) {}.use { it.cover(listOf(base), listOf(base)) }

        assertThat(whole).isTrue()
        assertThat(watcher.size).isEqualTo(0)
        assertThat(unwatched).isFalse()
    }
}
