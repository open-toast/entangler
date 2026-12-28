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
