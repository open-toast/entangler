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

package com.toasttab.entangler.evals

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.client.need
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText

class RowsTest {
    @TempDir
    lateinit var given: Path

    private fun temporary(): Path =
        Files.createTempDirectory(given.toRealPath(), "evals")

    @Test
    fun `writes one row per line and skips non-object lines when reading rows back`() {
        val file = temporary().resolve("results.jsonl")

        assertThat(records(file)).isEmpty()
        record(file, json("""{"run": "a"}"""))
        Files.writeString(file, file.readText() + "not json\n")
        record(file, json("""{"run": "b"}"""))

        assertThat(records(file).map { it.need("run") }).containsExactly("a", "b").inOrder()
    }

    @Test
    fun `counts sessions with turns unless the row says otherwise`() {
        val rows =
            listOf("""{"run": "a", "turns": 3}""", """{"run": "b", "turns": 3, "ran": true}""", """{"run": "c", "turns": 0}""")
                .plus(listOf("""{"run": "d", "turns": 3, "ran": false}""", """{"run": "e", "turns": 3, "ran": null}""", """{"run": "f"}"""))
                .mapNotNull { row<ResultRow>(it) }

        assertThat(ran(rows).map { it.run }).containsExactly("a", "b").inOrder()
    }

    @Test
    fun `sums known session costs`() {
        assertThat(
            spent(
                listOf(
                    """{"run": "a", "cost_usd": 1.5}""",
                    """{"run": "b", "cost_usd": null}""",
                    """{"run": "c"}""",
                    """{"run": "d", "cost_usd": 2}"""
                ).map {
                    row<ResultRow>(it)!!
                }
            )
        ).isEqualTo(3.5)
    }

    @Test
    fun `expands a leading tilde to the home directory`() {
        assertThat(expand("~/.claude", "/home/dev")).isEqualTo("/home/dev/.claude")
        assertThat(expand("~", "/home/dev")).isEqualTo("/home/dev")
        assertThat(expand("/opt/~/x", "/home/dev")).isEqualTo("/opt/~/x")
        assertThat(expand("~other/x", "/home/dev")).isEqualTo("~other/x")
    }

    @Test
    fun `resolves symlinks in the existing part of a path`() {
        val directory = temporary()
        val link = Files.createSymbolicLink(directory.resolve("link"), Files.createDirectory(directory.resolve("real")))

        assertThat(real(link.resolve("not/there/../yet"))).isEqualTo(directory.resolve("real/not/yet"))
        assertThat(real(link)).isEqualTo(directory.resolve("real"))
    }
}
