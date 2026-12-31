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
import com.toasttab.entangler.analyzer.api.tool.ToolHalf
import com.toasttab.entangler.analyzer.detekt.settings.DetektSettings
import org.junit.jupiter.api.Test
import java.io.File
import java.lang.management.ManagementFactory
import java.lang.ref.WeakReference
import java.net.URLClassLoader
import java.nio.file.Files
import java.util.ServiceLoader
import javax.management.ObjectName

private const val LOADERS = 3
private const val DIAGNOSTICS = "com.sun.management:type=DiagnosticCommand"
private val SHARED = listOf(ToolHalf::class.java.packageName, DetektSettings::class.java.packageName)
private val directory = Files.createTempDirectory("detekt-unloading")
private val jar = directory.resolve("lib.jar").also { write(it, directory.resolve("work"), "Api" to "public class Api {}") }

private class SharedParent : ClassLoader(getPlatformClassLoader()) {
    private val worker = SharedParent::class.java.classLoader

    override fun loadClass(name: String, resolve: Boolean): Class<*> =
        if (name.substringBeforeLast('.') in SHARED) worker.loadClass(name) else super.loadClass(name, resolve)
}

class UnloadingTest {
    @Test
    fun `all detekt class loaders are collectible after detekt and its tool halves close`() {
        val closed = List(LOADERS) { ranAndClosed() }
        collect()

        assertThat(closed.count { it.get() != null }).isEqualTo(0)
    }

    /**
     * Even with age-based retention disabled, the first GC ages soft references. The heap histogram triggers a second GC
     * that clears those unused since the first.
     */
    private fun collect() {
        ManagementFactory.getMemoryMXBean().gc()
        val server = ManagementFactory.getPlatformMBeanServer()
        val _ =
            server.invoke(
                ObjectName(DIAGNOSTICS),
                "gcClassHistogram",
                arrayOf(emptyArray<String>()),
                arrayOf(Array<String>::class.java.name)
            )
    }

    private fun ranAndClosed(): WeakReference<ClassLoader> {
        val classpath = System.getProperty("java.class.path").split(File.pathSeparator).map { File(it).toURI().toURL() }
        val made = mutableListOf<WeakReference<ClassLoader>>()
        Thread
            .ofVirtual()
            .start {
                URLClassLoader(classpath.toTypedArray(), SharedParent()).use { loader ->
                    made += WeakReference(loader)
                    Thread.currentThread().contextClassLoader = loader
                    val halves = List(2) { half(loader) }
                    halves.forEach { it.analyze(request("shared", directory, jar, "package app\n\nfun f() {\n}\n")) }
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
