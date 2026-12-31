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
import com.toasttab.entangler.analyzer.api.Entered
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.lint.tool.entered.EnteringChecks
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.createDirectories

private const val AT_ONCE = 8

class SessionEntryTest {
    @TempDir
    lateinit var temporary: Path

    private fun together(environments: List<String>): Entered {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), EnteringChecks::class.java)
        return withLint { lint ->
            val loader = Thread.currentThread().contextClassLoader
            val replies = ConcurrentHashMap<Int, Result<ToolReply>>()
            val ask = { index: Int ->
                val module = root.resolve("request$index").createDirectories()
                replies[index] =
                    runCatching {
                        lint.lintMain(
                            module,
                            checks,
                            module.resolve("app/src/main/kotlin/Read$index.kt"),
                            "class Read$index\n",
                            environment = environments[index],
                        )
                    }
            }
            val threads = environments.indices.map { index -> Thread { ask(index) }.also { it.contextClassLoader = loader } }
            Entered { emptyList() }.install { environments.distinct().forEach { ask(environments.indexOf(it)) } }
            val entered = Entered { threads }
            entered.install {
                threads.forEach(Thread::start)
                threads.forEach(Thread::join)
            }
            environments.indices.forEach { replies.getValue(it).getOrThrow() }
            entered
        }
    }

    @Test
    fun `serializes runs in one compiler session for the same environment`() {
        val entered = together(List(AT_ONCE) { "app" })

        assertThat(listOf(entered.sessions, entered.most)).containsExactly(1, 1).inOrder()
    }

    @Test
    fun `different environments each serialize runs in their own compiler session`() {
        val environments = listOf("one", "two")

        val entered = together(List(AT_ONCE) { environments[it % environments.size] })

        assertThat(listOf(entered.sessions, entered.most)).containsExactly(environments.size, 1).inOrder()
    }
}
