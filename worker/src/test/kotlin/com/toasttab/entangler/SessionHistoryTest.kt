package com.toasttab.entangler

import com.toasttab.entangler.engine.SessionHistory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

private const val IDLE = 30 * 60_000L

class SessionHistoryTest {
    private var now = 0L
    private val history = SessionHistory(IDLE) { now }

    @Test
    fun `reusing a session returns no reason`() {
        history.note("lint:a", "lint:app", true)

        assertNull(history.note("lint:a", "lint:app", false))
    }

    @Test
    fun `reports first use for the first session for a purpose`() {
        assertEquals("first use", history.note("lint:a", "lint:app", true))
        assertEquals("first use", history.note("lint:b", "lint:other", true))
    }

    @Test
    fun `a new session for the same purpose reports changed inputs`() {
        history.note("lint:a", "lint:app", true)

        assertEquals("inputs changed", history.note("lint:b", "lint:app", true))
    }

    @Test
    fun `reports eviction when a session is rebuilt before the idle timeout`() {
        history.note("lint:a", "lint:app", true)
        now += IDLE - 1

        assertEquals("evicted", history.note("lint:a", "lint:app", true))
    }

    @Test
    fun `reports closed idle when a session is rebuilt after the idle timeout`() {
        history.note("lint:a", "lint:app", true)
        now += 1_000
        history.note("lint:a", "lint:app", false)
        now += IDLE

        assertEquals("closed idle", history.note("lint:a", "lint:app", true))
    }
}
