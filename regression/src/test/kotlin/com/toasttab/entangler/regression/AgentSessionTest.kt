package com.toasttab.entangler.regression

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class AgentSessionTest {
    @Test
    fun `uses the first session id from Claude Code events`() {
        val output = """{"type":"system","session_id":"first"}""" + "\n" + """{"type":"result","session_id":"second"}""" + "\n"

        assertThat(sessionOf(output)).isEqualTo("first")
    }

    @Test
    fun `uses the thread id from Codex events`() {
        assertThat(sessionOf("""{"type":"thread.started","thread_id":"thread"}""")).isEqualTo("thread")
    }

    @Test
    fun `skips non-event lines and empty ids`() {
        val output = listOf("Reading prompt", "[1, 2]", """{"session_id":""}""", """{"session_id":"","thread_id":"thread"}""").joinToString("\n")

        assertThat(sessionOf(output)).isEqualTo("thread")
    }

    @Test
    fun `returns no session if output has no id`() {
        assertThat(sessionOf("")).isNull()
        assertThat(sessionOf("""{"type":"error"}""")).isNull()
    }
}
