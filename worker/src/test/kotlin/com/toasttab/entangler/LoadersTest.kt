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
import com.toasttab.entangler.analyzer.api.tool.ToolHalf
import com.toasttab.entangler.engine.Loaders
import com.toasttab.entangler.engine.Spared
import com.toasttab.entangler.probe.Probe
import com.toasttab.entangler.probe.ProbeSettings
import com.toasttab.entangler.probe.Unclosable
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.outputStream

private const val THREADS = 8
private const val USER = "probe"
private val SERVICE = "META-INF/services/${ToolHalf::class.java.name}"

class LoadersTest(
    @param:TempDir private val temporary: Path
) {
    private val directory = temporary.resolve("loaders").createDirectories()
    private val loaders = Loaders(ProbeSettings::class.java)

    private fun used(name: String, jars: List<Path> = listOf(jar(name))): ToolHalf<ProbeSettings> =
        loaders.ask(USER, name, jars) { it }

    @Test
    fun `creates a new loader for the same jars under a different name`() {
        val jars = listOf(jar("a"))

        assertThat(used("changed", jars)).isNotSameInstanceAs(used("a", jars))
    }

    @Test
    fun `recreates the least recently used loader on demand after eviction at capacity`() {
        val a = used("a")
        val b = used("b")
        used("a")

        used("c")

        assertThat(used("a")).isSameInstanceAs(a)
        assertThat(used("b")).isNotSameInstanceAs(b)
    }

    @Test
    fun `keeps a loader open until its caller finishes even if others are requested`() {
        val held =
            loaders.ask(USER, "a", listOf(jar("a"))) { inUse ->
                val b = used("b")
                used("c")

                assertThat(used("a")).isSameInstanceAs(inUse)
                assertThat(used("b")).isNotSameInstanceAs(b)
                inUse
            }
        used("c")
        used("d")

        assertThat(used("a")).isNotSameInstanceAs(held)
    }

    @Test
    fun `creates the tool half on first request and skips loaders without one in askCreated`() {
        val probes = Loaders(ProbeSettings::class.java)
        val none = Loaders(ProbeSettings::class.java)
        val jars = listOf(jar("a"))

        assertThat(probes.askCreated(USER) { it.count() }).isEmpty()
        assertThat(probes.ask(USER, "a", jars) { it.count() }).isEqualTo(0)
        assertThat(probes.askCreated(USER) { it.count() }).containsExactly(0)
        assertThrows<NoSuchElementException> { none.ask(USER, "a", listOf(jar("unnamed", null))) {} }
        assertThat(none.askCreated(USER) { it }).isEmpty()
    }

    @Test
    fun `each user gets its own instance of the tool class named by the jars`() {
        val jars = listOf(jar("a"))

        val one = loaders.ask(USER, "a", jars) { it }
        val other = loaders.ask("another", "a", jars) { it }

        assertThat(one).isInstanceOf(Probe::class.java)
        assertThat(other).isNotSameInstanceAs(one)
        assertThat(loaders.askCreated("another") { it }).containsExactly(other)
    }

    @Test
    fun `closes an excess loader and its tool half when the last user finishes`() {
        val first = loaders.ask(USER, "a", listOf(jar("a"))) { it as Probe }
        loaders.ask(USER, "b", listOf(jar("b"))) { it }
        val closedWithinLimit = first.closed

        loaders.ask(USER, "c", listOf(jar("c"))) { it }

        assertThat(closedWithinLimit).isFalse()
        assertThat(first.closed).isTrue()
    }

    @Test
    fun `replaces the loader and answers the request even if closing the tool fails`() {
        val failing = listOf(jar("a", Unclosable::class.java.name))
        val first = loaders.ask(USER, "a", failing) { it as Unclosable }
        used("b")

        val answered = used("c")

        assertThat(answered).isInstanceOf(Probe::class.java)
        assertThat(first.attempts).isEqualTo(1)
        assertThat(loaders.ask(USER, "a", failing) { it }).isNotSameInstanceAs(first)
    }

    @Test
    fun `tool requests and close calls run on separate threads that exit before returning`() {
        val jars = listOf(jar("a"))
        val asked = loaders.ask(USER, "a", jars) { Thread.currentThread() }
        val created = loaders.askCreated(USER) { Thread.currentThread() }.single()
        val first = loaders.ask(USER, "a", jars) { it as Probe }
        used("b")

        used("c")

        val threads = listOf(asked, created, checkNotNull(first.closedOn))
        assertThat(threads.toSet()).hasSize(threads.size)
        assertThat(threads).doesNotContain(Thread.currentThread())
        assertThat(threads.map { it.isAlive }).containsExactly(false, false, false)
    }

    @Test
    fun `shedding closes idle loaders even below the limit and keeps active loaders open`() {
        val idle = loaders.ask(USER, "a", listOf(jar("a"))) { it as Probe }

        val shed = loaders.ask(USER, "b", listOf(jar("b"))) { inUse -> loaders.shed() to (inUse as Probe).closed }

        assertThat(shed).isEqualTo(1 to false)
        assertThat(idle.closed).isTrue()
        assertThat(loaders.shed()).isEqualTo(1)
    }

    @Test
    fun `keeps loaders requested since the last cleanup and closes the rest`() {
        val steady = loaders.ask(USER, "a", listOf(jar("a"))) { it as Probe }
        val idle = loaders.ask(USER, "b", listOf(jar("b"))) { it as Probe }

        val first = loaders.spare()
        used("a")
        val second = loaders.spare()
        val during = loaders.ask(USER, "a", listOf(jar("a"))) { loaders.spare() to steady.closed }
        val last = loaders.spare()

        assertThat(first).isEqualTo(Spared(0, 2))
        assertThat(second).isEqualTo(Spared(1, 1))
        assertThat(idle.closed).isTrue()
        assertThat(during).isEqualTo(Spared(0, 1) to false)
        assertThat(last).isEqualTo(Spared(1, 0))
        assertThat(steady.closed).isTrue()
    }

    @Test
    fun `host spares loaders in every pool it handed out`() {
        val synced = SyncedRepository(temporary)
        val host = hostOver(synced.home, synced.worktree)
        val pools = List(2) { host.pool(ProbeSettings::class.java) }
        pools.forEach { pool -> pool.ask(USER, "a", listOf(jar("a"))) {} }

        assertThat(host.spare()).isEqualTo(Spared(0, 2))
        assertThat(host.spare()).isEqualTo(Spared(2, 0))
    }

    @Test
    fun `the host closes idle loaders in every pool it handed out`() {
        val synced = SyncedRepository(temporary)
        val host = hostOver(synced.home, synced.worktree)
        val pools = List(2) { host.pool(ProbeSettings::class.java) }
        pools.forEach { pool -> pool.ask(USER, "a", listOf(jar("a"))) {} }

        assertThat(host.shed()).isEqualTo(2)
        assertThat(host.shed()).isEqualTo(0)
    }

    @Test
    fun `reuses the loader's tool half`() {
        val jars = listOf(jar("a"))

        assertThat(loaders.ask(USER, "a", jars) { System.identityHashCode(it) })
            .isEqualTo(loaders.ask(USER, "a", jars) { System.identityHashCode(it) })
    }

    @Test
    fun `concurrent requests share the same loader`() {
        val jars = listOf(jar("a"))
        val pool = Executors.newFixedThreadPool(THREADS)
        val together = CountDownLatch(1)

        val found =
            List(THREADS) {
                pool.submit<Any> {
                    together.await()
                    used("a", jars)
                }
            }
        together.countDown()

        assertThat(found.map { it.get() }.toSet().size).isEqualTo(1)
        pool.close()
    }

    private fun jar(name: String, provider: String? = Probe::class.java.name): Path =
        directory.resolve("$name.jar").also { jar ->
            ZipOutputStream(jar.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry(if (provider == null) "empty" else SERVICE))
                zip.write(provider.orEmpty().toByteArray())
                zip.closeEntry()
            }
        }
}
