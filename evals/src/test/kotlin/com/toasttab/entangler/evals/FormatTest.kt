package com.toasttab.entangler.evals

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class FormatTest {
    @Test
    fun `rounding matches the formatted value`() {
        assertThat(rounded(2.675, 2)).isEqualTo(2.67)
        assertThat(rounded(1.005, 1)).isEqualTo(1.0)
    }

    @Test
    fun `formats dollars to two places and omits the rate for missing costs`() {
        assertThat(dollars(0.4321)).isEqualTo("$0.43")
        assertThat(dollars(null)).isEqualTo("no rate")
    }

    @Test
    fun `an empty collection has no median`() {
        assertThat(median(listOf(4.0, 1.0, 3.0, 2.0))).isEqualTo(2.5)
        assertThat(assertThrows<IllegalStateException> { median(emptyList()) }).hasMessageThat().isEqualTo("no median of no values")
    }
}
