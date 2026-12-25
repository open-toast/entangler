package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.engine.Hosted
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

    private fun used(name: String): Hosted =
        loaders.use(name, listOf(jar(name))) { it }

    @Test
    fun `reuses the loader for the same name`() {
        assertThat(used("a")).isSameInstanceAs(used("a"))
    }

    @Test
    fun `creates a new loader for the same jars under a different name`() {
        val jars = listOf(jar("a"))

        assertThat(loaders.use("changed", jars) { it }).isNotSameInstanceAs(loaders.use("a", jars) { it })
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
        val held = loaders.borrow("a", listOf(jar("a")))
        val b = used("b")
        used("c")

        assertThat(used("a")).isSameInstanceAs(held)
        assertThat(used("b")).isNotSameInstanceAs(b)

        loaders.release(held)
        used("c")
        used("d")

        assertThat(used("a")).isNotSameInstanceAs(held)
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
                    loaders.use("a", jars) { it }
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
