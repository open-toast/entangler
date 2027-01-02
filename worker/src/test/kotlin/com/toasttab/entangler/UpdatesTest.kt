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
import com.toasttab.entangler.workspace.GIT
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.writeText
import com.toasttab.entangler.workspace.git as gitSays

private val INSTALLED = "a".repeat(40)
private val NEWER = "b".repeat(40)
private val NEWEST = "c".repeat(40)
private val HOUR = Duration.ofHours(1)
private val LAUNCHER = Path.of("/opt/entangler/bin/entangle")

private fun differs(main: String): String =
    "entangler on main ($main) differs from this installation (aaaaaaa). To update, run: $LAUNCHER update"

private class Repository(
    directory: Path,
    var main: String?
) {
    var lookups = 0
    var now: Instant = Instant.EPOCH + Duration.ofHours(10)
    val cache: Path = directory.resolve("updates").createDirectories().resolve("var/update.json")

    fun updates(stamp: String?): Updates =
        Updates(stamp, cache, LAUNCHER, { now }) {
            lookups++
            main
        }
}

class UpdatesTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `stays silent when main matches the installed commit`() {
        val updates = Repository(temporary, INSTALLED).updates(INSTALLED)

        updates.refresh()

        assertThat(updates.difference()).isNull()
    }

    @Test
    fun `reports both commits when main differs from the installed commit`() {
        val updates = Repository(temporary, NEWER).updates("$INSTALLED\n")

        updates.refresh()

        assertThat(updates.difference()).isEqualTo(differs("bbbbbbb"))
    }

    @Test
    fun `checks main again after an hour`() {
        val repository = Repository(temporary, NEWER)
        val updates = repository.updates(INSTALLED)
        updates.refresh()
        repository.now += HOUR - Duration.ofMillis(1)
        updates.refresh()
        assertThat(repository.lookups).isEqualTo(1)

        repository.main = NEWEST
        repository.now += Duration.ofMillis(1)
        updates.refresh()

        assertThat(repository.lookups).isEqualTo(2)
        assertThat(updates.difference()).isEqualTo(differs("ccccccc"))
    }

    @Test
    fun `failed lookups keep the last result and retry in an hour`() {
        val repository = Repository(temporary, NEWER)
        val updates = repository.updates(INSTALLED)
        updates.refresh()
        repository.main = null
        repository.now += HOUR

        updates.refresh()
        updates.refresh()

        assertThat(repository.lookups).isEqualTo(2)
        assertThat(updates.difference()).isEqualTo(differs("bbbbbbb"))
    }

    @Test
    fun `workers on the same build reuse the saved lookup result`() {
        val repository = Repository(temporary, NEWER)
        repository.updates(INSTALLED).refresh()

        val restarted = repository.updates(INSTALLED)
        restarted.refresh()

        assertThat(repository.lookups).isEqualTo(1)
        assertThat(restarted.difference()).isEqualTo(differs("bbbbbbb"))
    }

    @Test
    fun `a new build drops the old result and checks main right away`() {
        val repository = Repository(temporary, NEWER)
        repository.updates(INSTALLED).refresh()
        repository.main = null

        val upgraded = repository.updates(NEWER)
        assertThat(upgraded.difference()).isNull()
        upgraded.refresh()

        assertThat(repository.lookups).isEqualTo(2)
        assertThat(upgraded.difference()).isNull()
    }

    @Test
    fun `skips the lookup for a build without a commit`() {
        val repository = Repository(temporary, NEWER)

        for (stamp in listOf(null, "", "HEAD")) {
            val updates = repository.updates(stamp)
            updates.refresh()
            assertThat(updates.difference()).isNull()
        }

        assertThat(repository.lookups).isEqualTo(0)
    }

    @Test
    fun `ignores lookup results that aren't commits`() {
        val updates = Repository(temporary, "fatal: could not read from remote repository").updates(INSTALLED)

        updates.refresh()

        assertThat(updates.difference()).isNull()
    }

    @Test
    fun `notifies each session once and again when main changes`() {
        val repository = Repository(temporary, NEWER)
        val updates = repository.updates(INSTALLED)
        updates.refresh()

        assertThat(updates.tell("one")).isEqualTo(updates.difference())
        assertThat(updates.tell("one")).isNull()
        assertThat(updates.tell("two")).isEqualTo(updates.difference())

        repository.main = NEWEST
        repository.now += HOUR
        updates.refresh()

        assertThat(updates.tell("one")).isEqualTo(differs("ccccccc"))
    }

    @Test
    fun `reports an available update even if caching it for the next worker fails`() {
        val inTheWay = temporary.resolve("updates.txt").createFile()
        val updates = Updates(INSTALLED, inTheWay.resolve("update.json"), LAUNCHER, { Instant.EPOCH + HOUR }) { NEWER }

        updates.refresh()

        assertThat(updates.difference()).isEqualTo(differs("bbbbbbb"))
    }

    @Test
    fun `reads the main commit from origin and reports it as unknown without an origin`() {
        val base = temporary.resolve("origin").createDirectories().toRealPath()
        val origin = base.resolve("origin").createDirectories()
        origin.resolve("README.md").writeText("tool\n")
        git(origin, listOf("init", "--quiet", "--initial-branch=main"))
        git(origin, listOf("add", "."))
        git(origin, listOf("commit", "--quiet", "-m", "first"))
        val clone = base.resolve("clone")
        git(base, listOf("clone", "--quiet", origin.toString(), clone.toString()))

        assertThat(mainCommit(clone)).isEqualTo(gitSays(origin, listOf("rev-parse", "HEAD"))!!.trim())
        assertThat(mainCommit(origin)).isNull()
    }

    @Test
    fun `main's commit stays unknown if git times out or fails to start reading the checkout's ssh command`() {
        val base = temporary.resolve("updates-silent").createDirectories().toRealPath()
        val origin = base.resolve("origin").createDirectories()
        origin.resolve("README.md").writeText("tool\n")
        git(origin, listOf("init", "--quiet", "--initial-branch=main"))
        git(origin, listOf("add", "."))
        git(origin, listOf("commit", "--quiet", "-m", "first"))
        val clone = base.resolve("clone")
        git(base, listOf("clone", "--quiet", origin.toString(), clone.toString()))

        val known = UNANSWERING.map { silent -> mainCommit(clone, silentOn("config", silent)) }

        assertThat(known).containsExactly(null, null)
        assertThat(mainCommit(clone, GIT)).isNotNull()
    }
}
