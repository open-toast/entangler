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
    private val loaders = Loaders(2, Disk())

    @Test
    fun `reuses the loader for the same classpath`() {
        val jars = listOf(jar("a"))

        assertThat(loaders.get(jars, emptyList())).isSameInstanceAs(loaders.get(jars, emptyList()))
    }

    @Test
    fun `recreates the least recently used loader on demand after eviction at capacity`() {
        val a = loaders.get(listOf(jar("a")), emptyList())
        val b = loaders.get(listOf(jar("b")), emptyList())
        loaders.get(listOf(jar("a")), emptyList())

        val c = loaders.get(listOf(jar("c")), emptyList())

        assertThat(loaders.all()).containsExactly(a, c).inOrder()
        assertThat(loaders.get(listOf(jar("a")), emptyList())).isSameInstanceAs(a)
        assertThat(loaders.get(listOf(jar("b")), emptyList())).isNotSameInstanceAs(b)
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
                    loaders.get(jars, emptyList())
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
