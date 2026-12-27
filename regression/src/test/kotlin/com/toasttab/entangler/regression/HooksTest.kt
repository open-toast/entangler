package com.toasttab.entangler.regression

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test

private const val LAUNCHER = "/opt/entangler (1)/bin/entangle"

private fun reply(json: String): Reply =
    replyOf(Json.parseToJsonElement(json).jsonObject)

class HooksTest {
    @Test
    fun `an empty reply has no effect`() {
        assertThat(reply("{}")).isEqualTo(Reply(Effect.NOTHING, "", emptyList()))
    }

    @Test
    fun `passes reply context to the agent`() {
        val reply = reply("""{"hookSpecificOutput": {"hookEventName": "PreToolUse", "additionalContext": "Fix them now."}}""")

        assertThat(reply).isEqualTo(Reply(Effect.TOLD, "Fix them now.", emptyList()))
    }

    @Test
    fun `ignores empty reply context`() {
        assertThat(reply("""{"hookSpecificOutput": {"additionalContext": ""}}""").effect).isEqualTo(Effect.NOTHING)
    }

    @Test
    fun `a blocking reply gives its reason regardless of context`() {
        val reply = reply("""{"decision": "block", "reason": "Findings remain.", "hookSpecificOutput": {"additionalContext": "More."}}""")

        assertThat(reply).isEqualTo(Reply(Effect.BLOCKED, "Findings remain.", emptyList()))
        assertThat(reply("""{"decision": "block"}""")).isEqualTo(Reply(Effect.BLOCKED, "", emptyList()))
    }

    @Test
    fun `only a block decision blocks the turn`() {
        assertThat(reply("""{"decision": "approve", "reason": "Fine."}""").effect).isEqualTo(Effect.NOTHING)
    }

    @Test
    fun `lists permissionDecision and updatedInput keys as interventions`() {
        val specific = """{"permissionDecision": "deny", "updatedInput": {"command": "true"}, "additionalContext": "No."}"""

        assertThat(
            reply("""{"hookSpecificOutput": $specific}""")
        ).isEqualTo(Reply(Effect.TOLD, "No.", listOf("permissionDecision", "updatedInput")))
        assertThat(reply("""{"hookSpecificOutput": {"updatedInput": null}}""").intervened).containsExactly("updatedInput")
        assertThat(reply("""{"permissionDecision": "deny"}""").intervened).isEmpty()
    }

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
