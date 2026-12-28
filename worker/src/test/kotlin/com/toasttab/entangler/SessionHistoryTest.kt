/*
 * Copyright (c) 2026 Toast, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.engine.SessionHistory
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant

private val IDLE = Duration.ofMinutes(30)

class SessionHistoryTest {
    private var now = Instant.EPOCH
    private val history = SessionHistory(IDLE) { now }

    @Test
    fun `reusing a session returns no reason`() {
        history.note("lint:a", "lint:app", true)

        assertThat(history.note("lint:a", "lint:app", false)).isNull()
    }

    @Test
    fun `reports first use for the first session for a purpose`() {
        assertThat(history.note("lint:a", "lint:app", true)).isEqualTo("first use")
        assertThat(history.note("lint:b", "lint:other", true)).isEqualTo("first use")
    }

    @Test
    fun `a new session for the same purpose reports changed inputs`() {
        history.note("lint:a", "lint:app", true)

        assertThat(history.note("lint:b", "lint:app", true)).isEqualTo("inputs changed")
    }

    @Test
    fun `reports eviction when a session is rebuilt before the idle timeout`() {
        history.note("lint:a", "lint:app", true)
        now += IDLE - Duration.ofMillis(1)

        assertThat(history.note("lint:a", "lint:app", true)).isEqualTo("evicted")
    }

    @Test
    fun `reports closed idle when a session is rebuilt after the idle timeout`() {
        history.note("lint:a", "lint:app", true)
        now += Duration.ofSeconds(1)
        history.note("lint:a", "lint:app", false)
        now += IDLE

        assertThat(history.note("lint:a", "lint:app", true)).isEqualTo("closed idle")
    }
}
