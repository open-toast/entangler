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

package com.toasttab.entangler.client

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class TablesTest {
    @Test
    fun `prints a header, separator and one line per row followed by a blank line`() {
        assertThat(table(listOf("A", "B"), listOf(listOf("x", 1), listOf("y", 2)))).isEqualTo("| A | B |\n|---|---|\n| x | 1 |\n| y | 2 |\n\n")
        assertThat(table(listOf("A"), emptyList())).isEqualTo("| A |\n|---|\n\n")
    }

    @Test
    fun `prints the table header, separator and rows in order`() {
        assertThat(tableLines(listOf("A", "B"), listOf(listOf("x", 1.5)))).containsExactly("| A | B |", "|---|---|", "| x | 1.5 |").inOrder()
        assertThat(tableRow(listOf("only"))).isEqualTo("| only |")
    }
}
