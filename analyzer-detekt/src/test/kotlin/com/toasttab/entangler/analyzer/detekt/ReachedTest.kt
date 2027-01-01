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

package com.toasttab.entangler.analyzer.detekt

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.nio.file.Path

private val first = Path.of("lib/First.kt")
private val second = Path.of("lib/Second.kt")
private val third = Path.of("lib/Third.kt")
private val gone = Path.of("lib/Gone.kt")
private val files =
    listOf(Outrun(third, setOf("Third")), Outrun(second, setOf("Second", "second")), Outrun(first, setOf("First")), Outrun(gone, setOf("Gone")))
private val texts =
    mapOf(
        first to "package lib\n\nclass First : Second()\n",
        second to "package lib\n\nopen class Second\n",
        third to "package lib\n\nclass Third\n"
    )

class ReachedTest {
    @Test
    fun `follows references transitively to only the files that declare the names used`() {
        val reached = reached(listOf("package app\n\nval made = lib.First()\n"), files, texts::get)

        assertThat(reached).containsExactly(first, second).inOrder()
    }

    @Test
    fun `follows references from multiple files and stops at unreadable files`() {
        val reached =
            reached(
                listOf("package app\n", "val third: Third? = null\n", "val gone: Gone? = null // First\n"),
                files,
                texts.filterKeys { it != first }::get
            )

        assertThat(reached).containsExactly(third, first, gone).inOrder()
    }

    @Test
    fun `finds no dependencies if no declaration matches a name in use`() {
        assertThat(reached(listOf("package app\n\nval firstly = 1\n"), files, texts::get)).isEmpty()
    }
}
