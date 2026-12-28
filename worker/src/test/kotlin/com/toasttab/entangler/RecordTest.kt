package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Verdict
import com.toasttab.entangler.engine.Analysis
import com.toasttab.entangler.harness.claude.ClaudeCode
import com.toasttab.entangler.session.Record
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Test
import java.time.Duration

class RecordTest {
    @Test
    fun `event log keeps only the start of the first line of an analyzer failure`() {
        val record = Record()
        val said = "could not parse ${"x".repeat(400)}\n    val secret = \"from the file\""
        record.note("app/A.kt", "detekt", Analysis(Verdict(Outcome.FAILED, emptyList(), said), Duration.ZERO, false))

        val event = ClaudeCode().event(parseObject("""{"hook_event_name":"Stop","session_id":"s"}""")!!)!!
        val noted = record.entry(event, monotonic(), emptyList(), false).list("analyses").filterIsInstance<JsonObject>().single().str("note")

        assertThat(noted).isEqualTo(said.take(300))
    }
}
