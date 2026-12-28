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

package com.toasttab.entangler.regression

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val FOUND = "var/regression/extension/note.sample\n  sample     OK        0.4 ms\n    1:1 SampleRule: a sample finding\n"

class ExtensionTest {
    @TempDir
    lateinit var root: Path

    private val home
        get() = root.resolve("home")
    private val printed = mutableListOf<String>()
    private val launched = mutableListOf<List<String>>()

    private val seen = mutableListOf<Pair<String?, Boolean>>()

    private fun run(check: String, status: String): Int {
        val jar = root.resolve("built").createDirectories().resolve("sample-extension.jar")
        jar.writeText("jar")
        val checks = Checks(printed::add)
        Extending(home, jar, checks) { words ->
            launched += words
            val dropped = home.resolve("extensions/sample-extension.jar")
            seen += dropped.takeIf { it.exists() }?.readText() to home.resolve("var/regression/extension/note.sample").exists()
            when (words.first()) {
                "check" -> check
                "status" -> status
                else -> ""
            }
        }.run()
        return checks.finish()
    }

    @Test
    fun `passes when the worker reports the sample finding and lists the jar it started with`() {
        val status = run(FOUND, "pid 1\nextensions other.jar, sample-extension.jar\nheap\n")

        assertThat(status).isEqualTo(0)
        assertThat(launched).containsExactly(
            listOf("stop"),
            listOf("check", home.resolve("var/regression/extension/note.sample").toString()),
            listOf("status"),
            listOf("stop")
        ).inOrder()
        assertThat(seen).containsExactly("jar" to true, "jar" to true, "jar" to true, null to false).inOrder()
        assertThat(printed.last()).isEqualTo("all held")
    }

    @Test
    fun `fails and cleans up if the worker omits the finding or leaves the jar off the list`() {
        val status = run("var/regression/extension/note.sample\n", "pid 1\nheap\n")

        assertThat(status).isEqualTo(1)
        assertThat(printed.filter { it.startsWith("FAIL") }).hasSize(2)
        assertThat(home.resolve("extensions/sample-extension.jar").exists()).isFalse()
        assertThat(launched.last()).containsExactly("stop")
    }
}
