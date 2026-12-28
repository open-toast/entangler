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
import kotlin.io.path.writeText

private const val FOUND =
    "app/note.sample\n  sample     OK        0.4 ms\n" +
        "    1:1 SampleRule: a sample finding in :app, whose build has sampleCheck: true\n" +
        "    1:1 SampleTool: the tool half ran for :app, own loader true, reaches the worker's analyzers false\n" +
        "    1:1 SampleWorker: the worker reaches the tool half's classes false\n"
private const val LISTED = "pid 1\nextensions other.jar, reader.jar, sample.jar\nheap\n"
private const val NAMING = "The analyzers behind the Gradle tasks detekt, sampleCheck check each source file."
private const val PLAIN = "The analyzers behind the Gradle tasks detekt check each source file."
private val DROPPED = listOf("extensions/sample.jar", "extensions/reader.jar", "extensions/sample-tool/tool.jar")

class ExtensionTest {
    @TempDir
    lateinit var root: Path

    private val home
        get() = root.resolve("home")
    private val worktree
        get() = root.resolve("work")
    private val printed = mutableListOf<String>()
    private val launched = mutableListOf<List<String>>()

    private val seen = mutableListOf<Pair<Boolean, Boolean>>()

    private fun run(checked: String, status: String, told: (Boolean) -> String): Int {
        val sample = root.resolve("built")
        listOf("sample.jar", "reader.jar", "sample-tool/tool.jar").forEach {
            sample.resolve(it).parent.createDirectories()
            sample.resolve(it).writeText("jar")
        }
        worktree.resolve("app").createDirectories()
        val checks = Checks(printed::add)
        val extending =
            Extending(
                home = home,
                sample = sample,
                worktree = worktree,
                checks = checks,
                launch = { words ->
                    launched += words
                    seen += there() to worktree.resolve("app/note.sample").exists()
                    when (words.first()) {
                        "check" -> if (there()) checked else "app/note.sample\n"
                        "status" -> status
                        else -> ""
                    }
                },
                greeted = { told(there()) },
            )
        extending.run()
        return checks.finish()
    }

    private fun there(): Boolean =
        DROPPED.all { home.resolve(it).exists() }

    @Test
    fun `passes when only the worker with the extension reports its task and finding`() {
        val status = run(FOUND, LISTED) { if (it) NAMING else PLAIN }

        val scratch = worktree.resolve("app/note.sample").toString()
        assertThat(status).isEqualTo(0)
        assertThat(launched)
            .containsExactly(
                listOf("stop"),
                listOf("sync", worktree.toString()),
                listOf("check", scratch),
                listOf("status"),
                listOf("stop"),
                listOf("sync", worktree.toString()),
                listOf("check", scratch),
                listOf("stop")
            )
            .inOrder()
        assertThat(seen.map { it.first }).containsExactly(true, true, true, true, false, false, false, false).inOrder()
        assertThat(seen.map { it.second }).containsExactly(true, true, true, true, true, true, true, false).inOrder()
        assertThat(home.resolve("extensions/sample-tool").exists()).isFalse()
        assertThat(printed.last()).isEqualTo("all held")
    }

    @Test
    fun `fails and cleans up when the extension, its finding and its task are all missing`() {
        val status = run("app/note.sample\n", "pid 1\nheap\n") { PLAIN }

        assertThat(status).isEqualTo(1)
        assertThat(printed.filter { it.startsWith("FAIL") }).hasSize(5)
        assertThat(there()).isFalse()
        assertThat(worktree.resolve("app/note.sample").exists()).isFalse()
        assertThat(launched.last()).containsExactly("stop")
    }

    @Test
    fun `fails if the task or finding still appears after removing the extension`() {
        val status = run(FOUND, LISTED) { NAMING }

        assertThat(status).isEqualTo(1)
        assertThat(printed.filter { it.startsWith("FAIL") }).hasSize(1)
    }
}
