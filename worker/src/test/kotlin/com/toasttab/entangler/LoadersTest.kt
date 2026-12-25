package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.engine.Loaders
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.path.writeText

private const val THREADS = 8

class LoadersTest {
    private val directory = Files.createTempDirectory("loaders")
    private val loaders = Loaders(2)

    @Test
    fun `reuses the loader for the same name`() {
        val jars = listOf(jar("a"))

        assertThat(loaders.get("a", jars)).isSameInstanceAs(loaders.get("a", jars))
    }

    @Test
    fun `creates a new loader for the same jars under a different name`() {
        val jars = listOf(jar("a"))

        assertThat(loaders.get("changed", jars)).isNotSameInstanceAs(loaders.get("a", jars))
    }

    @Test
    fun `recreates the least recently used loader on demand after eviction at capacity`() {
        val a = loaders.get("a", listOf(jar("a")))
        val b = loaders.get("b", listOf(jar("b")))
        loaders.get("a", listOf(jar("a")))

        val c = loaders.get("c", listOf(jar("c")))

        assertThat(loaders.all()).containsExactly(a, c).inOrder()
        assertThat(loaders.get("a", listOf(jar("a")))).isSameInstanceAs(a)
        assertThat(loaders.get("b", listOf(jar("b")))).isNotSameInstanceAs(b)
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
                    loaders.get("a", jars)
                }
            }
        together.countDown()

        assertThat(found.map { it.get(10, TimeUnit.SECONDS) }.toSet().size).isEqualTo(1)
        pool.shutdown()
        assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue()
    }

    private fun jar(name: String): Path =
        directory.resolve("$name.jar").also { it.writeText(name) }
}
