package com.toasttab.entangler.regression

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test

private const val LAUNCHER = "/opt/entangler (1)/bin/entangle"
private val EVENT: JsonObject =
    Json
        .parseToJsonElement(
            """
            {"event": "PreToolUse", "tool": "Bash", "blocked": false, "took": 0, "note": null, "empty": "", "none": [], "bare": {},
             "tasks": {"asked": ["detekt"], "verdict": "problems found"}, "told": [{"rule": "NewApi"}, {"rule": "MaxLineLength"}], "count": 2}
            """
        ).jsonObject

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

    @Test
    fun `text returns only string values`() {
        assertThat(EVENT.text("event")).isEqualTo("PreToolUse")
        assertThat(EVENT.text("empty")).isEmpty()
        assertThat(EVENT.text("count")).isNull()
        assertThat(EVENT.text("note")).isNull()
        assertThat(EVENT.text("tasks")).isNull()
        assertThat(EVENT.text("absent")).isNull()
    }

    @Test
    fun `child returns an object or an empty object if missing`() {
        assertThat(EVENT.child("tasks").text("verdict")).isEqualTo("problems found")
        assertThat(EVENT.child("told")).isEmpty()
        assertThat(EVENT.child("absent")).isEmpty()
    }

    @Test
    fun `items returns array elements or an empty list for non-arrays`() {
        assertThat(EVENT.items("told")).hasSize(2)
        assertThat(EVENT.items("tasks")).isEmpty()
        assertThat(EVENT.items("absent")).isEmpty()
    }

    @Test
    fun `has rejects null, false, zero and empty values`() {
        assertThat(listOf("event", "tasks", "told", "count").filterNot { EVENT.has(it) }).isEmpty()
        assertThat(listOf("blocked", "took", "note", "empty", "none", "bare", "absent").filter { EVENT.has(it) }).isEmpty()
    }
}
