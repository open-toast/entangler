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

private val SPACES = Regex("[ \\n]+")

class ScratchTest {
    @Test
    fun `typed problems add a safe call on a non-null value to the other problems`() {
        val added = "\n    fun length(text: String): Int = text?.length ?: 0\n"

        assertThat(Scratch.TYPED_PROBLEMS).isEqualTo(Scratch.PROBLEMS.removeSuffix("}\n") + added + "}\n")
    }

    @Test
    fun `unformatted content differs from clean content only in spacing on one line`() {
        val clean = Scratch.CLEAN.lines()
        val unformatted = Scratch.UNFORMATTED.lines()
        val differing = clean.indices.filter { clean[it] != unformatted[it] }

        assertThat(unformatted).hasSize(clean.size)
        assertThat(differing).hasSize(1)
        assertThat(Scratch.UNFORMATTED.replace(SPACES, "")).isEqualTo(Scratch.CLEAN.replace(SPACES, ""))
    }

    @Test
    fun `conflicted content wraps both versions of the problem function in conflict markers`() {
        val expected =
            """
            package com.example.todo

            class EntanglerRegression {
            <<<<<<< HEAD
                fun now(): Long = java.time.Instant.now().toEpochMilli()
            =======
                fun now(): Long = 0
            >>>>>>> other
            }

            """.trimIndent()

        assertThat(Scratch.CONFLICTED).isEqualTo(expected)
    }

    @Test
    fun `creates a faulty layout, its landscape version, a landscape-only layout and an ids layout`() {
        val names = Scratch.LAYOUTS.keys.map { it.substringAfter("/res/") }

        assertThat(
            names
        )
            .containsExactly(
                "layout/entangler_regression.xml",
                "layout-land/entangler_regression.xml",
                "layout-land/entangler_regression_alone.xml",
                "layout/entangler_regression_ids.xml",
            )
        assertThat(Scratch.LAYOUTS.filterValues { it == Scratch.LAYOUT_PROBLEMS }.keys).containsExactly(Scratch.LAYOUT_RELATIVE)
        assertThat(Scratch.LAYOUT_PLANTED.keys).containsExactly(Scratch.LAYOUT_RELATIVE, Scratch.ALONE_RELATIVE, Scratch.IDS_RELATIVE)
        assertThat(Scratch.LAYOUT_IDS).contains("@id/${Scratch.LAYOUT_RELATIVE.substringAfterLast('/').removeSuffix(".xml")}\"")
    }

    @Test
    fun `plants a duplicate view id, hardcoded text and an image without a description in the layout`() {
        val lines = Scratch.LAYOUT_PROBLEMS.lines()

        assertThat(lines.filter { "android:id=\"@+id/entangler_regression\"" in it }).hasSize(2)
        assertThat(lines[16].trim()).isEqualTo("android:text=\"Planted\"")
        assertThat(lines[6].trim()).isEqualTo("<ImageView")
        assertThat(Scratch.LAYOUT_PROBLEMS).doesNotContain("contentDescription")
        assertThat(Scratch.LAYOUT_CLEAN).doesNotContain("android:id")
    }
}
