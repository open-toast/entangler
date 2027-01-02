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

package com.toasttab.entangler.analyzer.api

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.lang.management.ManagementFactory
import java.lang.ref.SoftReference
import java.net.URLClassLoader
import java.nio.file.Path
import javax.tools.ToolProvider
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private class Kept(
    val array: Array<Any?>
)

private val kept = Kept(arrayOfNulls(2))
private val softly = mutableListOf<SoftReference<Any>>()

private class Loadable(
    directory: Path
) {
    val hot: Path by lazy {
        val classes = directory.resolve("hot").createDirectories()
        val methods =
            (0 until HOT_METHODS).joinToString("") { method ->
                val body = (0 until HOT_STATEMENTS).joinToString("") { "s = s * 31 + (x ^ ${it + method});\n" }
                "static int m$method(int x) {\nint s = $method;\n${body}return s;\n}\n"
            }
        val calls = (0 until HOT_METHODS).joinToString("") { "s += m$it(r);\n" }
        val run = "public void run() {\nint s = 0;\nint r = 0;\nwhile (!stop) {\n${calls}r++;\n}\nsum = s;\n}\n"
        val fields = "public volatile boolean stop;\npublic int sum;\n"
        val source = classes.resolve("Hot.java").also { it.writeText("public class Hot implements Runnable {\n$fields$methods$run}\n") }
        check(ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", classes.toString(), source.toString()) == 0)
        classes
    }

    val cleared: Path by lazy {
        val classes = directory.resolve("cleared").createDirectories()
        val fields =
            "static final java.lang.ref.ReferenceQueue<Object> QUEUE = new java.lang.ref.ReferenceQueue<>();\n" +
                "static final java.util.List<Cleared> ALL = new java.util.ArrayList<>();\n"
        val made = "public Cleared() {\nsuper(new Object(), QUEUE);\nALL.add(this);\n}\n"
        val source = classes.resolve("Cleared.java")
        source.writeText("public class Cleared extends java.lang.ref.PhantomReference<Object> {\n$fields$made}\n")
        check(ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", classes.toString(), source.toString()) == 0)
        classes
    }
}

private lateinit var loadable: Loadable

private const val QUEUED =
    "Current compiles: \nC2 CompilerThread0  12094       4       Hot::m118 (6595 bytes)\n\nC1 compile queue:\nEmpty\n\n" +
        "C2 compile queue:\n  12101       4       Hot::m125 (6602 bytes)\n\n"
private const val UNQUEUED = "Current compiles: \n\nC1 compile queue:\nEmpty\n\nC2 compile queue:\nEmpty\n\n"
private const val RESTING =
    "\"main\" #3 [8707] prio=5 os_prio=31 cpu=41.90ms elapsed=2.17s tid=0x1 nid=8707 runnable  [0x2]\n" +
        "   java.lang.Thread.State: RUNNABLE\n\n" +
        "\"C2 CompilerThread0\" #19 [25603] daemon prio=9 os_prio=31 cpu=303.61ms tid=0x3 nid=25603 waiting on condition  [0x0]\n" +
        "   java.lang.Thread.State: RUNNABLE\n   No compile task\n\n" +
        "\"C1 CompilerThread0\" #27 [26115] daemon prio=9 os_prio=31 cpu=162.77ms tid=0x4 nid=26115 waiting on condition  [0x0]\n" +
        "   java.lang.Thread.State: RUNNABLE\n   No compile task\n\n"

class HeldTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `reports the reference chain from a static field to a retained object`() {
        val watched = listOf(watchedKept(), Watched(URLClassLoader(emptyArray())))

        val held = held(temporary, watched)

        assertThat(held).hasSize(1)
        assertThat(held.single()).endsWith(
            "class ${HeldTest::class.java.name}Kt.kept -> ${Kept::class.java.name}.array -> [Ljava.lang.Object;[1] -> java.net.URLClassLoader"
        )
    }

    @Test
    fun `a soft reference alone does not retain an object`() {
        val loader = URLClassLoader(emptyArray())
        softly += SoftReference(loader)

        assertThat(held(temporary, listOf(Watched(loader)))).hasSize(1)
        assertThat(held(temporary, listOf(watchedSoftly()))).isEmpty()
    }

    @Test
    fun `threads that just exited do not retain their context class loader`() {
        val watched = List(ROUNDS) { ended() }

        assertThat(held(temporary, watched)).isEmpty()
    }

    @Test
    fun `pending JIT compilations do not retain the class loader after the calling thread exits`() {
        assumeTrue(ManagementFactory.getCompilationMXBean() != null)
        val held = List(ROUNDS) { held(temporary, listOf(compiling())) }

        assertThat(held.flatten()).isEmpty()
    }

    @Test
    fun `a softly reachable class loader is not retained by its own reference just cleared by GC`() {
        val held = List(ROUNDS) { held(temporary, listOf(clearing())) }

        assertThat(held.flatten()).isEmpty()
    }

    @Test
    fun `the compiler is idle only when all queues are empty`() {
        assertThat(unqueued(QUEUED)).isFalse()
        assertThat(unqueued(UNQUEUED)).isTrue()
    }

    @Test
    fun `a compiler thread is busy while compiling or before it starts waiting for more work`() {
        val compiling = RESTING.replace("No compile task", "Compiling: 12094       4       Hot::m118 (6595 bytes)")
        val ending = RESTING.replace("nid=25603 waiting on condition", "nid=25603 runnable")

        assertThat(resting(RESTING)).isTrue()
        assertThat(resting(compiling)).isFalse()
        assertThat(resting(ending)).isFalse()
    }

    @Test
    fun `rejects JVM compiler output missing queues or compiler threads`() {
        assertThat(runCatching { unqueued("Current compiles: \n") }.exceptionOrNull()).isInstanceOf(IllegalStateException::class.java)
        assertThat(runCatching { resting("\"main\" #3 runnable\n") }.exceptionOrNull()).isInstanceOf(IllegalStateException::class.java)
    }

    private fun compiling(): Watched {
        val loader = URLClassLoader(arrayOf(loadable.hot.toUri().toURL()), ClassLoader.getPlatformClassLoader())
        val running = loader.loadClass("Hot").getDeclaredConstructor().newInstance()
        val thread = Thread(running as Runnable)
        thread.start()
        while ("Hot::" !in compiler("compilerQueue").substringAfter(QUEUE)) {
            Thread.onSpinWait()
        }
        running.javaClass.getField("stop").setBoolean(running, true)
        thread.join()
        loader.close()
        return Watched(loader)
    }

    private fun clearing(): Watched {
        val loader = URLClassLoader(arrayOf(loadable.cleared.toUri().toURL()), ClassLoader.getPlatformClassLoader())
        val made = loader.loadClass("Cleared").getDeclaredConstructor()
        repeat(CLEARED) { made.newInstance() }
        softly += SoftReference(loader)
        return Watched(loader)
    }

    private fun watchedKept(): Watched {
        val loader = URLClassLoader(emptyArray())
        kept.array[1] = loader
        return Watched(loader)
    }

    private fun watchedSoftly(): Watched {
        val loader = URLClassLoader(emptyArray())
        softly += SoftReference(loader)
        return Watched(loader)
    }

    private fun ended(): Watched {
        val loader = URLClassLoader(emptyArray())
        val threads = List(THREADS) { Thread { }.apply { contextClassLoader = loader } }
        threads.forEach(Thread::start)
        threads.forEach(Thread::join)
        return Watched(loader)
    }

    companion object {
        @JvmStatic
        @TempDir
        lateinit var shared: Path

        @JvmStatic
        @BeforeAll
        fun compile() {
            loadable = Loadable(shared)
        }
    }
}

private const val ROUNDS = 3
private const val THREADS = 4
private const val HOT_METHODS = 150
private const val HOT_STATEMENTS = 400
private const val QUEUE = "compile queue:"
private const val CLEARED = 1000
