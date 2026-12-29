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

package com.toasttab.entangler.regression.extension.tool

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.tool.ToolFinding
import com.toasttab.entangler.analyzer.api.tool.ToolHalf
import com.toasttab.entangler.analyzer.api.tool.ToolOutcome
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import com.toasttab.entangler.regression.extension.settings.SampleSettings
import org.junit.jupiter.api.Test
import java.net.URL
import java.net.URLClassLoader
import java.time.Duration

private val SHARED = listOf(ToolHalf::class.java.packageName, SampleSettings::class.java.packageName)
private val REQUEST = ToolRequest("notes/a.sample", "anything\n", "/checkout", "", 0, SampleSettings(":app"))

private class SharedParent : ClassLoader(getPlatformClassLoader()) {
    private val worker = SharedParent::class.java.classLoader

    override fun loadClass(name: String, resolve: Boolean): Class<*> =
        if (name.substringBeforeLast('.') in SHARED) worker.loadClass(name) else super.loadClass(name, resolve)
}

private fun holding(type: Class<*>): URL =
    type.protectionDomain.codeSource.location

private fun finding(own: Boolean, worker: Boolean): ToolFinding =
    ToolFinding(
        "SampleTool",
        "the tool half ran for :app, own loader $own, reaches the worker's analyzers $worker",
        "notes/a.sample",
        1,
        1,
        "error"
    )

class SampleToolTest {
    @Test
    fun `worker loads the tool in a separate class loader without access to worker analyzers`() {
        val reply =
            URLClassLoader(arrayOf(holding(SampleTool::class.java), holding(Unit::class.java)), SharedParent()).use { loader ->
                @Suppress("UNCHECKED_CAST")
                val half = loader.loadClass(SampleTool::class.java.name).getConstructor().newInstance() as ToolHalf<SampleSettings>
                half.analyze(REQUEST)
            }

        assertThat(reply.outcome).isSameInstanceAs(ToolOutcome.TOLD)
        assertThat(reply.findings).containsExactly(finding(own = true, worker = false))
    }

    @Test
    fun `tool on the worker classpath shares its class loader and can access its analyzers`() {
        assertThat(SampleTool().analyze(REQUEST).findings).containsExactly(finding(own = false, worker = true))
    }

    @Test
    fun `count, trim and release return zero after analysis`() {
        val half = SampleTool()
        half.analyze(REQUEST)

        assertThat(half.count()).isEqualTo(0)
        assertThat(half.trim(Duration.ZERO)).isEqualTo(0)
        assertThat(half.release(listOf("/checkout"))).isEqualTo(0)
    }
}
