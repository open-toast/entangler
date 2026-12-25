package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat

internal fun await(done: () -> Boolean) {
    val deadline = System.currentTimeMillis() + 20_000
    while (!done() && System.currentTimeMillis() < deadline) {
        Thread.sleep(20)
    }
    assertThat(done()).isTrue()
}
