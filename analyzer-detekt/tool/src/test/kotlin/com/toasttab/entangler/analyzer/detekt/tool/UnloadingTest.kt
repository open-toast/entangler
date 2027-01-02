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

package com.toasttab.entangler.analyzer.detekt.tool

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.Watched
import com.toasttab.entangler.analyzer.api.held
import com.toasttab.entangler.analyzer.api.tool.ToolHalf
import com.toasttab.entangler.analyzer.detekt.settings.DetektSettings
import com.toasttab.entangler.analyzer.detekt.settings.DetektSource
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.ServiceLoader
import kotlin.io.path.createDirectories

private const val LOADERS = 3
private val SHARED = listOf(ToolHalf::class.java.packageName, DetektSettings::class.java.packageName)

private class SharedParent : ClassLoader(getPlatformClassLoader()) {
    private val worker = SharedParent::class.java.classLoader

    override fun loadClass(name: String, resolve: Boolean): Class<*> =
        if (name.substringBeforeLast('.') in SHARED) worker.loadClass(name) else super.loadClass(name, resolve)
}

class UnloadingTest(
    @param:TempDir private val temporary: Path
) {
    private val directory = temporary.resolve("detekt-unloading").createDirectories()
    private val jar = directory.resolve("lib.jar").also { write(it, directory.resolve("work"), "Api" to "public class Api {}") }

    @Test
    fun `closing both detekt tool halves and their class loader releases the loader`() {
        val closed = List(LOADERS) { ranAndClosed() }

        assertThat(held(temporary.resolve("held").createDirectories(), closed)).isEmpty()
    }

    private fun ranAndClosed(): Watched {
        val classpath = System.getProperty("java.class.path").split(File.pathSeparator).map { File(it).toURI().toURL() }
        val made = mutableListOf<Watched>()
        Thread
            .ofVirtual()
            .start {
                URLClassLoader(classpath.toTypedArray(), SharedParent()).use { loader ->
                    made += Watched(loader)
                    Thread.currentThread().contextClassLoader = loader
                    val halves = List(2) { half(loader) }
                    val beside = listOf(DetektSource("src/main/kotlin/app/Beside.kt", "package app\n\nfun beside(): Int = 1\n"))
                    halves.forEach { it.analyze(request("shared", directory, jar, "package app\n\nfun f(): Int = beside()\n", own = beside)) }
                    halves.forEach { (it as AutoCloseable).close() }
                }
            }
            .join()
        return made.single()
    }

    @Suppress("UNCHECKED_CAST")
    private fun half(loader: ClassLoader): ToolHalf<DetektSettings> =
        ServiceLoader.load(ToolHalf::class.java, loader).first() as ToolHalf<DetektSettings>
}
