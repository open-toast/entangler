package com.toasttab.entangler.bridge.protocol

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

private val PROTOCOL = DetektProtocol::class.java.packageName
private val TYPES =
    listOf(
        DetektProtocol::class,
        DetektRequest::class,
        DetektReply::class,
        DetektIssue::class,
        CompileError::class,
        LintProtocol::class,
        LintRequest::class,
        LintReply::class,
        SpotlessProtocol::class,
        SpotlessRequest::class,
        SpotlessRequest.Step::class,
        SpotlessReply::class,
        SpotlessFormatted::class,
        SpotlessUnreadable::class,
        SpotlessLint::class,
        SpotlessFailure::class,
    ).map { it.java }

class ProtocolTest {
    @Test
    fun `bridge signatures use only JDK and protocol types shared with the worker`() {
        val named =
            TYPES.flatMap { type ->
                type.declaredConstructors.flatMap { it.parameterTypes.toList() } +
                    type.declaredMethods.flatMap { it.parameterTypes.toList() + it.returnType } +
                    type.declaredFields.map { it.type }
            }

        val foreign =
            named.map { generateSequence(it) { type -> type.componentType }.last() }.distinct()
                .filterNot { it.isPrimitive || it.name.startsWith("java.") || it.packageName == PROTOCOL }

        assertThat(foreign).isEmpty()
    }
}
