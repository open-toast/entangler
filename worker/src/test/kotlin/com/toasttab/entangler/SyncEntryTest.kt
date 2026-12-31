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
import com.toasttab.entangler.workspace.Routed
import com.toasttab.entangler.workspace.SyncEntry
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test

class SyncEntryTest {
    @Test
    fun `writes all known sync details on one log line and omits unknowns`() {
        val entry =
            SyncEntry(
                asked = "2026-01-02T03:04:05Z",
                started = "2026-01-02T03:04:06Z",
                queueSeconds = 1.0,
                checkout = "/a/checkout",
                build = ".",
                trigger = "its build script changed",
                triggerPath = "app/src/main/kotlin/A.kt",
                outcome = "stored",
                seconds = 12.5,
                routed = Routed(route = "the Tooling API", drawn = true, block = 9, readAgain = 1, differs = mapOf(":app" to listOf("plugins"))),
            )

        val line = entry.line()
        val read = Json.decodeFromString<SyncEntry>(line)

        assertThat(line).doesNotContain("\n")
        assertThat(
            line
        ).contains(""""outcome":"stored","seconds":12.5,"routed":{"route":"the Tooling API","drawn":true,"block":9,"readAgain":1,""")
        assertThat(line).contains(""""audited":false,"differs":{":app":["plugins"]}""")
        assertThat(line).doesNotContain("null")
        assertThat(line).doesNotContain("failure")
        assertThat(read.triggerPath).isEqualTo("app/src/main/kotlin/A.kt")
        assertThat(read.failure).isNull()
        assertThat(read.routed?.differs).containsExactly(":app", listOf("plugins"))
        assertThat(Json.decodeFromString<SyncEntry>("{}").line()).isEqualTo(SyncEntry().line())
    }
}
