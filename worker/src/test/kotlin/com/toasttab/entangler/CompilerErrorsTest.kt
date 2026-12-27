package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.bridge.protocol.CompileError
import com.toasttab.entangler.engine.compilerFindings
import org.junit.jupiter.api.Test

private val ERRORS =
    listOf(
        CompileError(9, 5, "No value passed for parameter 'label'.", "NO_VALUE_FOR_PARAMETER"),
        CompileError(4, 20, "Unresolved reference 'new_title'.", "UNRESOLVED_REFERENCE"),
        CompileError(4, 9, "Cannot infer type for type parameter 'T'.\n  Specify it explicitly.", "CANNOT_INFER_PARAMETER_TYPE"),
        CompileError(2, 8, "Cannot access class 'Gone'.", "MISSING_DEPENDENCY_CLASS"),
    )

class CompilerErrorsTest {
    @Test
    fun `reports all compiler errors in source order when code generation inputs are unchanged`() {
        val findings = compilerFindings(ERRORS, generating = false)

        assertThat(findings.map { "${it.line}:${it.column} ${it.analyzer} ${it.rule}" }).containsExactly(
            "2:8 kotlin MISSING_DEPENDENCY_CLASS",
            "4:9 kotlin CANNOT_INFER_PARAMETER_TYPE",
            "4:20 kotlin UNRESOLVED_REFERENCE",
            "9:5 kotlin NO_VALUE_FOR_PARAMETER",
        ).inOrder()
        assertThat(findings[1].message).isEqualTo("Cannot infer type for type parameter 'T'. Specify it explicitly.")
    }

    @Test
    fun `skips lines with unresolved references while code generation may still be pending`() {
        val findings = compilerFindings(ERRORS, generating = true)

        assertThat(findings.map { "${it.line}:${it.column} ${it.rule}" }).containsExactly("9:5 NO_VALUE_FOR_PARAMETER")
    }
}
