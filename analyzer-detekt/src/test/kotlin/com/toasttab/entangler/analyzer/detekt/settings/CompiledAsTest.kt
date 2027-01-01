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

package com.toasttab.entangler.analyzer.detekt.settings

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class CompiledAsTest {
    @Test
    fun `maps a file to its file class and each declared class in the package directory`() {
        val classes =
            compiledAs("lib/src/main/kotlin/lib/deep/tasks.kt", "package lib.deep\n\nclass Task\n\nfun made() = Task()\n", setOf("Task", "made"))

        assertThat(classes).containsExactly("lib/deep/TasksKt", "lib/deep/Task", "lib/deep/made").inOrder()
    }

    @Test
    fun `replaces invalid class name characters with underscores and prefixes invalid starts with one`() {
        val named = listOf("my-utils.kt", "1st.kt", "a.b.kt", ".kt").map { compiledAs(it, "fun one() = 1\n", emptySet()) }

        assertThat(named).containsExactly(listOf("My_utilsKt"), listOf("_1stKt"), listOf("A_bKt"), listOf("_Kt")).inOrder()
    }

    @Test
    fun `uses the explicit JVM name and includes both facade and part classes for multifile sources`() {
        val given = compiledAs("Given.kt", "@file:JvmName(\"Steps\")\n\npackage `lib`\n\nfun given() = 1\n", emptySet())
        val part = compiledAs("Part.kt", "@file:JvmName(\"Parts\")\n@file:JvmMultifileClass\n\npackage lib\n\nfun part() = 1\n", emptySet())

        assertThat(given).containsExactly("lib/Steps")
        assertThat(part).containsExactly("lib/Parts", "lib/Parts__PartKt").inOrder()
    }
}
