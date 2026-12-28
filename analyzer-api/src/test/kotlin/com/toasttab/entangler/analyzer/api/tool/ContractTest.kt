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

package com.toasttab.entangler.analyzer.api.tool

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

private val SHARED = setOf(CONTRACT)

class ContractTest {
    @Test
    fun `analyzer signatures use only JDK and contract types`() {
        assertThat(foreign(reachable(listOf(ToolHalf::class.java), SHARED), SHARED)).isEmpty()
    }

    @Test
    fun `checks types inside lists, nested types and types returned in replies`() {
        val inside = listOf(ToolFinding::class.java, CompileError::class.java, CompileError.Companion::class.java, Rewrite::class.java)

        assertThat(reachable(listOf(ToolHalf::class.java), SHARED)).containsAtLeastElementsIn(inside)
    }
}
