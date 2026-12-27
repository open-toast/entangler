package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.engine.Loaders
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.io.path.writeText

private const val THREADS = 8

class LoadersTest {
    private val directory = Files.createTempDirectory("loaders")
    private val loaders = Loaders(Runnable::class.java, "java.lang.Thread")

    private fun used(name: String, jars: List<Path> = listOf(jar(name))): Runnable =
        loaders.ask(name, jars) { it }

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
            loaders.ask("a", listOf(jar("a"))) { inUse ->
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
    fun `creates the bridge on first use and skips loaders that never created one`() {
        val lists = Loaders(MutableList::class.java, "java.util.ArrayList")
        val none = Loaders(Runnable::class.java, "no such bridge")
        val jars = listOf(jar("a"))

        assertThat(lists.askCreated { it.size }).isEmpty()
        assertThat(lists.ask("a", jars) { it.size }).isEqualTo(0)
        assertThat(lists.askCreated { it.size }).containsExactly(0)
        assertThrows<ClassNotFoundException> { none.ask("a", jars) {} }
        assertThat(none.askCreated { it }).isEmpty()
    }

    @Test
    fun `closes the loader and its bridge when the cache exceeds its limit and use ends`() {
        val sockets = Loaders(Socket::class.java, "java.net.Socket")
        val first = sockets.ask("a", listOf(jar("a"))) { it }
        sockets.ask("b", listOf(jar("b"))) { it }
        val closedWithinLimit = first.isClosed

        sockets.ask("c", listOf(jar("c"))) { it }

        assertThat(closedWithinLimit).isFalse()
        assertThat(first.isClosed).isTrue()
    }

    @Test
    fun `reuses the same bridge for a loader`() {
        val lists = Loaders(Collection::class.java, "java.util.ArrayList")
        val jars = listOf(jar("a"))

        assertThat(lists.ask("a", jars) { System.identityHashCode(it) }).isEqualTo(lists.ask("a", jars) { System.identityHashCode(it) })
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

    private fun jar(name: String): Path =
        directory.resolve("$name.jar").also { it.writeText(name) }
}
