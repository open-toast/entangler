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
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Verdict
import com.toasttab.entangler.engine.Analysis
import com.toasttab.entangler.harness.HookPayload
import com.toasttab.entangler.harness.claude.ClaudeCode
import com.toasttab.entangler.session.Record
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant

class RecordTest {
    @Test
    fun `event log keeps only the start of the first line of an analyzer failure`() {
        val record = Record()
        val said = "could not parse ${"x".repeat(400)}\n    val secret = \"from the file\""
        record.note("app/A.kt", "detekt", Analysis(Verdict(Outcome.FAILED, emptyList(), said), Duration.ZERO, false), null)

        val event = ClaudeCode().event(HookPayload.read("""{"hook_event_name":"Stop","session_id":"s"}""")!!)!!
        val noted = record.entry(event, Instant.EPOCH, Duration.ZERO, emptyList(), false).analyses.single().note

        assertThat(noted).isEqualTo(said.take(300))
    }

    @Test
    fun `logs the classpath only for runs where type resolution failed`() {
        val record = Record()
        val against = "/checkout/app/build/model/debug debug, 2 of 2 boot and 7 of 9 entries there, stamp 0a1b2c3d"
        record.note(
            "app/A.kt",
            "detekt-tr",
            Analysis(Verdict(Outcome.DEGRADED, emptyList(), "1 compiler errors", against = against), Duration.ZERO, false),
            null,
        )
        record.note("app/A.kt", "detekt", Analysis(Verdict(Outcome.OK, emptyList()), Duration.ZERO, false), 2)

        val event = ClaudeCode().event(HookPayload.read("""{"hook_event_name":"Stop","session_id":"s"}""")!!)!!
        val logged = record.entry(event, Instant.EPOCH, Duration.ZERO, emptyList(), false)

        assertThat(logged.analyses.map { it.against }).containsExactly(against, null).inOrder()
        assertThat(logged.analyses.map { it.retries }).containsExactly(null, 2).inOrder()
        assertThat(logged.line()).doesNotContain("\"against\":null")
    }
}
