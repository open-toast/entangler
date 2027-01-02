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

package com.toasttab.entangler.analyzer.lint.tool

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.Watched
import com.toasttab.entangler.analyzer.api.held
import com.toasttab.entangler.analyzer.api.tool.ToolHalf
import com.toasttab.entangler.analyzer.lint.settings.LintSettings
import com.toasttab.entangler.analyzer.lint.tool.counted.CountedChecks
import com.toasttab.entangler.analyzer.lint.tool.counted.LOADS
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.lang.ref.SoftReference
import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.concurrent.CountDownLatch

private const val SOURCE = "class Probe\n"
private const val FRAMES = 12
private const val REGISTRIES = "com.android.tools.lint.client.api.JarFileIssueRegistry"

private fun kept(lint: ToolHalf<LintSettings>): List<SoftReference<*>> {
    val kept = lint.javaClass.classLoader.loadClass(REGISTRIES).getDeclaredField("cache").also { it.isAccessible = true }.get(null)
    return (kept as Map<*, *>).values.map { it as SoftReference<*> }
}

private fun forget(directory: Path, lint: ToolHalf<LintSettings>, reading: (() -> List<String>) -> List<String>) {
    kept(lint).filter { softly -> reading { held(directory, listOf(watched(softly))) }.isEmpty() }.forEach { it.clear() }
}

/**
 * Parks the current thread before running `work`. When a virtual thread parks, it stores the stack frames below the park call on the
 * heap, so heap dumps list no stack roots for those frames.
 */
private fun <T> parked(frames: Int, work: () -> T): T {
    if (frames == 0) {
        val waiting = Thread.currentThread()
        val gate = CountDownLatch(1)
        val opening =
            Thread.ofPlatform().start {
                while (waiting.state != Thread.State.WAITING) {
                    Thread.onSpinWait()
                }
                gate.countDown()
            }
        gate.await()
        opening.join()
        return work()
    }
    return parked(frames - 1, work).also { check(frames > 0) }
}

private fun watched(softly: SoftReference<*>): Watched =
    Watched(checkNotNull(softly.get()))

private class Without(
    classpath: Array<URL>
) : URLClassLoader(classpath, SharedParent()) {
    override fun findClass(name: String): Class<*> =
        if (name.startsWith(CountedChecks::class.java.packageName)) throw ClassNotFoundException(name) else super.findClass(name)
}

class CheckJarsTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `loads a module's checks jar once per tool half across classpaths and garbage collections`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), CountedChecks::class.java)
        val file = root.resolve("app/src/main/kotlin/Probe.kt")
        System.clearProperty(LOADS)

        val loads =
            withLint(::Without) { lint ->
                lint.lintMain(root, checks, file, SOURCE)
                val first = Integer.getInteger(LOADS)
                lint.lintMain(root, checks, file, SOURCE, environment = "other")
                val second = Integer.getInteger(LOADS)
                forget(temporary, lint) { it() }
                lint.lintMain(root, checks, file, SOURCE)
                listOf(first, second, Integer.getInteger(LOADS))
            }

        assertThat(loads).containsExactly(1, 1, 1).inOrder()
    }

    @Test
    fun `reuses checks if the tool thread parks before the heap dump`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), CountedChecks::class.java)
        val file = root.resolve("app/src/main/kotlin/Probe.kt")
        System.clearProperty(LOADS)

        val loads =
            withLint(::Without) { lint ->
                lint.lintMain(root, checks, file, SOURCE)
                val first = Integer.getInteger(LOADS)
                forget(temporary, lint) { read -> parked(FRAMES, read) }
                lint.lintMain(root, checks, file, SOURCE)
                listOf(first, Integer.getInteger(LOADS))
            }

        assertThat(loads).containsExactly(1, 1).inOrder()
    }

    @Test
    fun `only lint's soft reference retains a jar's checks after the environment is released`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), CountedChecks::class.java)
        val file = root.resolve("app/src/main/kotlin/Probe.kt")

        val held =
            withLint(::Without) { lint ->
                lint.lintMain(root, checks, file, SOURCE)
                val released = lint.release(listOf("app"))
                held(temporary, kept(lint).map(::watched)) + listOf("released $released").filter { released != 1 }
            }

        assertThat(held).isEmpty()
    }
}
