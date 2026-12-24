package com.toasttab.entangler

import com.toasttab.entangler.engine.Loaders
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

private const val THREADS = 8

class LoadersTest {
    private val directory = Files.createTempDirectory("loaders")
    private val loaders = Loaders(2, Disk())

    @Test
    fun `reuses the loader for the same classpath`() {
        val jars = listOf(jar("a"))

        assertSame(loaders.get(jars, emptyList()), loaders.get(jars, emptyList()))
    }

    @Test
    fun `recreates the least recently used loader on demand after eviction at capacity`() {
        val a = loaders.get(listOf(jar("a")), emptyList())
        val b = loaders.get(listOf(jar("b")), emptyList())
        loaders.get(listOf(jar("a")), emptyList())

        val c = loaders.get(listOf(jar("c")), emptyList())

        assertEquals(listOf(a, c), loaders.all())
        assertSame(a, loaders.get(listOf(jar("a")), emptyList()))
        assertNotSame(b, loaders.get(listOf(jar("b")), emptyList()))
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

        assertEquals(1, found.map { it.get(10, TimeUnit.SECONDS) }.toSet().size)
        pool.shutdown()
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
    }

    private fun jar(name: String): Path =
        directory.resolve("$name.jar").also { it.writeText(name) }
}
