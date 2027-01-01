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

package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.File
import java.lang.management.ManagementFactory

@Timeout(300)
class ShortHeapTest {
    private fun run(mode: String): Pair<String, Int> {
        val java = ProcessHandle.current().info().command().orElse("java")
        val marking = if (Runtime.version().feature() >= RENAMED) "-XX:G1IHOP=70" else "-XX:InitiatingHeapOccupancyPercent=70"
        val measured = ManagementFactory.getRuntimeMXBean().inputArguments.filter { it.startsWith("-javaagent") }
        val options = listOf("-Xms$HEAP", "-Xmx$HEAP", "-XX:+UseG1GC", marking, "-XX:-G1UseAdaptiveIHOP", "-XX:+ExitOnOutOfMemoryError")
        val command = listOf(java) + measured + options + listOf("-classpath", System.getProperty("java.class.path"), MAIN, mode)
        val process = ProcessBuilder(command).redirectInput(File("/dev/null")).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val printed = process.inputStream.readAllBytes().decodeToString().trim()
        return printed to process.waitFor()
    }

    @Test
    fun `counts old generation usage even after a GC that only promoted objects into it`() {
        val (held, exit) = run("promoted")

        assertThat(exit).isEqualTo(0)
        assertThat(held.toLong()).isAtLeast(PROMOTED_MB * 1024L * 1024)
    }

    @Test
    fun `repeatedly closes sessions using 16 MB each before the heap fills up`() {
        val (closed, exit) = run("filled")

        assertThat(exit).isEqualTo(0)
        assertThat(closed.toInt()).isAtLeast(5)
    }
}

private const val MAIN = "com.toasttab.entangler.ShortHeapKt"
private const val HEAP = "384m"
private const val RENAMED = 27
