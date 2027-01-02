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
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import com.toasttab.entangler.analyzer.detekt.settings.DetektSettings
import com.toasttab.entangler.analyzer.detekt.settings.DetektSource
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.io.path.createDirectories

class DetektToolTest(
    @TempDir temporary: Path
) {
    private val directory = temporary.resolve("detekt-tool").createDirectories()
    private val jar = directory.resolve("lib.jar").also { write(it, directory.resolve("work"), "Api" to "public class Api {}") }

    private val called =
        directory.resolve("called.jar").also {
            write(it, directory.resolve("called"), "Api" to "public class Api { public static int one() { return 1; } }")
        }

    private fun file(index: Int, baseline: String? = null): ToolRequest<DetektSettings> =
        request(
            "shared",
            directory,
            jar,
            "package app\n\nfun unknown(): Int = missing${index}x()\n",
            "src/main/kotlin/app/File$index.kt",
            baseline,
        )

    @Test
    fun `skips rules and reports the error location for syntax or compiler errors`() {
        DetektTool().use { tool ->
            val clean = tool.analyze(request("shared", directory, jar, "package app\n\nfun f() {\n}\n"))
            val markers = tool.analyze(request("shared", directory, jar, "package app\n\nfun f() {\n}\n<<<<<<< HEAD\n"))
            val unresolved = tool.analyze(request("shared", directory, jar, "package app\n\nfun f() {\n    missing()\n}\n"))

            assertThat(clean.errors).isEmpty()
            assertThat(clean.findings.map { it.rule }).contains("EmptyFunctionBlock")
            assertThat(markers.errors.map { it.line }).containsExactly(5)
            assertThat(markers.findings).isEmpty()
            assertThat(unresolved.errors.map { it.line }).containsExactly(4)
            assertThat(unresolved.findings).isEmpty()
        }
    }

    @Test
    fun `errors-only requests skip rules on valid source and report error locations on invalid source`() {
        DetektTool().use { tool ->
            val clean = tool.analyze(request("shared", directory, jar, "package app\n\nfun f() {\n}\n", errorsOnly = true))
            val unresolved = tool.analyze(request("shared", directory, jar, "package app\n\nfun f() {\n    missing()\n}\n", errorsOnly = true))

            assertThat(clean.errors).isEmpty()
            assertThat(clean.findings).isEmpty()
            assertThat(unresolved.errors.map { it.line }).containsExactly(4)
        }
    }

    @Test
    fun `prefers neighboring sources over the classpath and reports errors only in the target file`() {
        DetektTool().use { tool ->
            val caller = "package app\n\nfun two(): Int = lib.Api.two() + helper()\n"
            val beside =
                listOf(
                    DetektSource("src/main/kotlin/lib/Api.kt", "package lib\n\nobject Api {\n    fun two(): Int = 2\n}\n"),
                    DetektSource("src/main/kotlin/app/Helper.kt", "package app\n\nfun helper(): Int = missing()\n")
                )
            val alone = tool.analyze(request("shared", directory, jar, caller))
            val together = tool.analyze(request("shared", directory, jar, caller, beside = beside))
            val after = tool.analyze(request("shared", directory, jar, caller))

            assertThat(alone.errors).isNotEmpty()
            assertThat(together.errors).isEmpty()
            assertThat(after.errors).hasSize(alone.errors.size)
        }
    }

    @Test
    fun `resolves a function and member from a broken sibling file if the classpath includes a class in its package`() {
        DetektTool().use { tool ->
            val caller = { from: String ->
                "package app\n\nimport $from.order\n\nfun checks() {\n    run {\n        order {\n            seeTotal()\n        }\n    }\n}\n"
            }
            val declaring = { within: String ->
                "package $within\n\nimport gone.Missing\n\nclass OrderPage(val other: Absent) {\n    fun seeTotal() = 1\n}\n\n" +
                    "fun order(checks: OrderPage.() -> Unit) = OrderPage(Absent()).checks()\n"
            }
            val known = listOf(DetektSource("src/testFixtures/kotlin/lib/Orders.kt", declaring("lib")))
            val unknown = listOf(DetektSource("src/testFixtures/kotlin/fixtures/Orders.kt", declaring("fixtures")))
            val unresolved =
                listOf(
                    "Cannot infer type for type parameter 'R'. Specify it explicitly.",
                    "Unresolved reference 'order'.",
                    "Unresolved reference 'seeTotal'."
                )

            val alone = tool.analyze(request("shared", directory, jar, caller("lib")))
            val together = tool.analyze(request("shared", directory, jar, caller("lib"), beside = known))
            val apart = tool.analyze(request("shared", directory, jar, caller("fixtures"), beside = unknown))

            assertThat(alone.errors.map { it.message }).containsAtLeastElementsIn(unresolved)
            assertThat(together.errors).isEmpty()
            assertThat(apart.errors.map { it.message }).containsAtLeastElementsIn(unresolved + "Unresolved reference 'fixtures'.")
        }
    }

    @Test
    fun `falls back to the classpath if the file compiles there but fails with neighboring sources`() {
        DetektTool().use { tool ->
            val caller = "package app\n\nfun f() {\n}\n\nfun one(): Any = lib.Api()\n"
            val beside = listOf(DetektSource("src/main/kotlin/lib/Api.kt", "package lib\n\nclass Api private constructor()\n"))

            val reply = tool.analyze(request("shared", directory, jar, caller, beside = beside))

            assertThat(reply.errors).isEmpty()
            assertThat(reply.findings.map { it.rule }).contains("EmptyFunctionBlock")
        }
    }

    @Test
    fun `keeps a missing argument error when task sources require the argument but stale classes don't`() {
        DetektTool().use { tool ->
            val caller = "package app\n\nfun one(): Int = lib.Api.one()\n"
            val changed =
                listOf(DetektSource("src/main/kotlin/lib/Api.kt", "package lib\n\nobject Api {\n    fun one(times: Int): Int = times\n}\n"))
            val other = listOf(DetektSource("src/debug/kotlin/app/Other.kt", "package app\n\nfun other(): Int = 2\n"))

            val compiled = tool.analyze(request("shared", directory, called, caller))
            val reply = tool.analyze(request("shared", directory, called, caller, beside = other, own = changed))

            assertThat(compiled.errors).isEmpty()
            assertThat(reply.errors.map { it.kind }).containsExactly("NO_VALUE_FOR_PARAMETER")
            assertThat(reply.findings).isEmpty()
        }
    }

    @Test
    fun `concurrent requests sharing a typed setup each get results for their own file`() {
        val tool = DetektTool()
        val threads = Executors.newFixedThreadPool(8)
        try {
            val replies = threads.invokeAll(List(48) { index -> Callable { tool.analyze(file(index)) } }).map { it.get() }

            replies.forEachIndexed { index, reply ->
                assertThat(reply.errors.single().message).contains("missing${index}x")
            }
        } finally {
            threads.shutdown()
            tool.close()
        }
    }

    @Test
    fun `closes the setup on failure and rebuilds it on the next request`() {
        DetektTool().use { tool ->
            tool.analyze(file(0))
            val broken = Files.writeString(directory.resolve("baseline.xml"), "not a baseline")

            assertThat(runCatching { tool.analyze(file(1, broken.toString())) }.isFailure).isTrue()
            assertThat(tool.analyze(file(2)).reused).isFalse()
            assertThat(tool.analyze(file(3)).reused).isTrue()
        }
    }
}
