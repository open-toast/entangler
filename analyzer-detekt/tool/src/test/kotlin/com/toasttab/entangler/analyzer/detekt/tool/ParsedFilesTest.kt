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
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.detekt.settings.DetektSource
import com.toasttab.entangler.analyzer.shared.Leftovers
import com.toasttab.entangler.analyzer.shared.Superseded
import com.toasttab.entangler.analyzer.shared.telling
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.time.InstantSource
import kotlin.io.path.createDirectories

private const val KEPT_SETUPS = 2
private const val ONE = "src/main/kotlin/app/One.kt"
private const val CHAINED = "src/main/kotlin/app/Chained.kt"
private const val PLAIN = "package app\n\nfun one(): Int = 1\n"
private const val ASKING = "package app\n\nfun one(times: Int): Int = times\n"
private const val CHAIN = "package app\n\nfun chained() = one()\n"
private const val CALLER = "package app\n\nfun caller(): Int = one()\n"
private const val TYPED = "package app\n\nval typed: Int = chained()\n"

private fun own(vararg files: Pair<String, String>): List<DetektSource> =
    files.map { (relPath, content) -> DetektSource(relPath, String(content.toCharArray())) }

private fun kinds(reply: ToolReply): List<String> =
    reply.errors.map { it.kind }

class ParsedFilesTest(
    @TempDir temporary: Path
) {
    private val directory = temporary.resolve("parsed-files").createDirectories()
    private val jar = directory.resolve("lib.jar").also { write(it, directory.resolve("work"), "Api" to "public class Api {}") }
    private val parsed = mutableListOf<String>()
    private val tool =
        DetektTool(
            InstantSource.system(),
            Leftovers.KNOWN,
            printing(),
            telling(),
            { parsed += directory.relativize(it).toString() },
            ::Superseded,
        )

    private fun ask(content: String, own: List<DetektSource>, name: String = "File.kt", setup: String = "kept"): ToolReply =
        tool.analyze(request(setup, directory, jar, content, "src/main/kotlin/app/$name", own = own))

    private fun parsedAfter(setup: String): Int {
        tool.analyze(request(setup, directory, jar, CALLER, own = own(ONE to PLAIN, CHAINED to CHAIN), limit = KEPT_SETUPS))
        return parsed.size
    }

    @Test
    fun `caches companion files from each retained setup's last request until the setup closes`() {
        tool.use {
            val first = listOf("a", "b", "c").map(::parsedAfter)
            val kept = listOf("c", "b").map(::parsedAfter)
            val beyond = listOf("a", "b", "c").map(::parsedAfter)
            val closed = tool.trim(Duration.ZERO)
            val after = listOf("c", "b").map(::parsedAfter)

            assertThat(first + kept + beyond).containsExactly(2, 4, 6, 6, 6, 8, 8, 10).inOrder()
            assertThat(closed).isEqualTo(KEPT_SETUPS)
            assertThat(after).containsExactly(12, 14).inOrder()
        }
    }

    @Test
    fun `reparses a supporting file on a later request only if its contents changed`() {
        tool.use {
            val first = ask(CALLER, own(ONE to PLAIN, CHAINED to CHAIN))
            val counted = parsed.toList()
            val other = ask(CALLER, own(ONE to PLAIN, CHAINED to CHAIN), name = "Other.kt")
            val same = parsed.toList()
            val changed = ask(CALLER, own(ONE to ASKING, CHAINED to CHAIN))
            val after = parsed.toList()
            val back = ask(CALLER, own(ONE to PLAIN, CHAINED to CHAIN))

            assertThat(listOf(first, other, back).flatMap(::kinds)).isEmpty()
            assertThat(kinds(changed)).containsExactly("NO_VALUE_FOR_PARAMETER")
            assertThat(counted).containsExactly(ONE, CHAINED)
            assertThat(same).isEqualTo(counted)
            assertThat(after).containsExactly(ONE, CHAINED, ONE).inOrder()
            assertThat(parsed).containsExactly(ONE, CHAINED, ONE, ONE).inOrder()
        }
    }

    @Test
    fun `resolves cached declarations against the current contents of other files`() {
        tool.use {
            val first = ask(TYPED, own(ONE to PLAIN, CHAINED to CHAIN))
            val changed = ask(TYPED, own(ONE to "package app\n\nfun one(): String = \"1\"\n", CHAINED to CHAIN))
            val back = ask(TYPED, own(ONE to PLAIN, CHAINED to CHAIN))

            assertThat(kinds(first)).isEmpty()
            assertThat(kinds(changed)).containsExactly("INITIALIZER_TYPE_MISMATCH")
            assertThat(kinds(back)).isEmpty()
            assertThat(parsed).containsExactly(ONE, CHAINED, ONE, ONE).inOrder()
        }
    }

    @Test
    fun `evicts a file omitted from a request and reparses it when needed again`() {
        tool.use {
            ask(CALLER, own(ONE to PLAIN, CHAINED to CHAIN))
            ask(CALLER, own(ONE to PLAIN))
            ask(CALLER, own(ONE to PLAIN, CHAINED to CHAIN))

            assertThat(parsed).containsExactly(ONE, CHAINED, CHAINED).inOrder()
        }
    }

    @Test
    fun `parses a supporting file when requested directly and reuses the other parsed files`() {
        tool.use {
            ask(CALLER, own(ONE to PLAIN, CHAINED to CHAIN))
            val own = ask("package app\n\nfun chained() = one(2)\n", own(ONE to PLAIN), name = "Chained.kt")
            val after = ask(CALLER, own(ONE to PLAIN, CHAINED to CHAIN))

            assertThat(kinds(own)).containsExactly("TOO_MANY_ARGUMENTS")
            assertThat(kinds(after)).isEmpty()
            assertThat(parsed).containsExactly(ONE, CHAINED, CHAINED).inOrder()
        }
    }

    @Test
    fun `reusing parsed files across requests gives the same results as a fresh setup per request`() {
        val files =
            listOf(
                ONE to PLAIN,
                CHAINED to CHAIN,
                "src/main/kotlin/app/Caller.kt" to "package app\n\nfun caller(): Int = one() + chained()\n\nfun empty() {\n}\n",
                "src/main/kotlin/app/Typed.kt" to TYPED,
                "src/main/kotlin/app/Shape.kt" to
                    "package app\n\nclass Shape(val sides: Int) {\n    fun more(): Shape = Shape(sides + one())\n}\n",
                "src/main/kotlin/app/Shapes.kt" to "package app\n\nfun shapes(): List<Shape> = listOf(Shape(chained()).more())\n",
            )
        val rounds = listOf(files, files.map { (path, content) -> path to if (path == ONE) ASKING else content }, files)
        val told = { reply: ToolReply -> kinds(reply) + reply.findings.map { "${it.line} ${it.rule}" } }
        tool.use { _ ->
            val answers =
                rounds.flatMapIndexed { round, held ->
                    held.map { (path, content) ->
                        val beside = held.filter { it.first != path }.toTypedArray()
                        val name = path.substringAfterLast('/')
                        val kept = told(ask(content, own(*beside), name))
                        val fresh = told(ask(content, own(*beside), name, setup = "fresh $round $name"))
                        kept to fresh
                    }
                }

            assertThat(answers.map { it.first }).isEqualTo(answers.map { it.second })
            assertThat(answers.count { it.first.isNotEmpty() }).isAtLeast(4)
        }
    }
}
