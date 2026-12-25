package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import java.time.Duration
import java.time.Instant

internal fun await(done: () -> Boolean) {
    val deadline = Instant.now() + Duration.ofSeconds(20)
    while (!done() && Instant.now() < deadline) {
        Thread.sleep(Duration.ofMillis(20))
    }
    assertThat(done()).isTrue()
}
