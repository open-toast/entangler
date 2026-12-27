package com.toasttab.entangler.bench

import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration

class PulseTest {
    @Test
    fun `rest is the period minus busy time, with a minimum of zero`() {
        assertThat(rest(Duration.ofMillis(2), Duration.ofMillis(10))).isEqualTo(Duration.ofMillis(8))
        assertThat(rest(Duration.ofMillis(10), Duration.ofMillis(10))).isEqualTo(Duration.ZERO)
        assertThat(rest(Duration.ofMillis(12), Duration.ofMillis(10))).isEqualTo(Duration.ZERO)
    }

    @Test
    fun `spins for the requested duration`() {
        assertThat(timed { spin(Duration.ofMillis(10)) }.first).isAtLeast(10.0)
        assertThat(timed { spin(Duration.ZERO) }.first).isLessThan(1000.0)
    }

    @Test
    fun `alternates busy time and rest until stopped`() {
        var beats = 0

        val (millis, result) = timed { Pulse { beats++ < 3 }.test(listOf("2000", "10000")) }

        assertThat(result.statusCode).isEqualTo(0)
        assertThat(beats).isEqualTo(4)
        assertThat(millis).isAtLeast(30.0)
    }

    @Test
    fun `requires both pulse times in whole microseconds`() {
        assertThat(Pulse { false }.test(listOf("2000")).statusCode).isEqualTo(1)
        assertThat(Pulse { false }.test(listOf("2000", "soon")).statusCode).isEqualTo(1)
    }
}
