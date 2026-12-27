package com.toasttab.entangler.regression

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

private const val LAUNCHER = "/opt/entangler (1)/bin/entangle"

class WorkerTest {
    @Test
    fun `extracts launcher commands in the order they appear`() {
        val text = "To check: $LAUNCHER check <file>\nTo format: $LAUNCHER format <file>, or $LAUNCHER mode off. Not /bin/entangle sync."

        assertThat(named(text, LAUNCHER)).containsExactly("check", "format", "mode").inOrder()
    }

    @Test
    fun `ignores commands for another launcher`() {
        assertThat(named("To check: /opt/entangler/bin/entangle check <file>", LAUNCHER)).isEmpty()
        assertThat(named("To check: /opt/entangler x1y/bin/entangle check <file>", LAUNCHER)).isEmpty()
    }
}
