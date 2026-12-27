package com.toasttab.entangler.evals

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class FormatTest {
    @Test
    fun `formats the nearest value with ties rounded to even`() {
        assertThat(fixed(0.125, 2)).isEqualTo("0.12")
        assertThat(fixed(2.5, 0)).isEqualTo("2")
        assertThat(fixed(3.5, 0)).isEqualTo("4")
        assertThat(fixed(1234.5678, 1)).isEqualTo("1234.6")
    }

    @Test
    fun `rounds apparent ties using the exact value`() {
        assertThat(fixed(2.675, 2)).isEqualTo("2.67")
        assertThat(fixed(1.005, 2)).isEqualTo("1.00")
        assertThat(fixed(0.05, 1)).isEqualTo("0.1")
    }

    @Test
    fun `preserves the sign when a negative number rounds to zero`() {
        assertThat(fixed(-0.5, 0)).isEqualTo("-0")
        assertThat(fixed(-1.5, 0)).isEqualTo("-2")
    }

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
    fun `median uses the middle value or averages the middle pair`() {
        assertThat(median(listOf(3.0, 1.0, 2.0))).isEqualTo(2.0)
        assertThat(median(listOf(4.0, 1.0, 3.0, 2.0))).isEqualTo(2.5)
        assertThrows<IllegalStateException> { median(emptyList()) }
    }

    @Test
    fun `prints a header, separator and one line per row followed by a blank line`() {
        assertThat(table(listOf("A", "B"), listOf(listOf("x", 1), listOf("y", 2)))).isEqualTo("| A | B |\n|---|---|\n| x | 1 |\n| y | 2 |\n\n")
        assertThat(table(listOf("A"), emptyList())).isEqualTo("| A |\n|---|\n\n")
    }
}
