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
    fun `hides compiler findings if a reference is unresolved and code generation may be pending`() {
        val binding =
            listOf(
                CompileError(13, 1, "Unresolved reference 'DialogBinding'.", "UNRESOLVED_REFERENCE"),
                CompileError(66, 31, "Cannot access 'val File.root: File': it is internal in file.", "INVISIBLE_REFERENCE"),
            )

        assertThat(compilerFindings(binding, generating = true)).isEmpty()
        assertThat(compilerFindings(ERRORS, generating = true)).isEmpty()
        assertThat(compilerFindings(binding, generating = false).map { it.line }).containsExactly(13, 66).inOrder()
    }

    @Test
    fun `keeps compiler findings if all references resolve even when code generation may be pending`() {
        val resolved = ERRORS.filter { it.kind == "NO_VALUE_FOR_PARAMETER" || it.kind == "CANNOT_INFER_PARAMETER_TYPE" }

        val findings = compilerFindings(resolved, generating = true)

        assertThat(findings.map { "${it.line}:${it.column} ${it.rule}" })
            .containsExactly("4:9 CANNOT_INFER_PARAMETER_TYPE", "9:5 NO_VALUE_FOR_PARAMETER")
            .inOrder()
    }
}
