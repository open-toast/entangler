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

package com.toasttab.entangler.bench

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class JfrSamplesTest {
    @Test
    fun `reads requested event fields and lists frames from innermost to outermost`() {
        val events = events(LISTING.lineSequence(), SAMPLES).toList()

        assertThat(
            events.map {
                it.kind
            }
        ).containsExactly("jdk.ExecutionSample", NATIVE_SAMPLE, "jdk.ExecutionSample", "jdk.ExecutionSample").inOrder()
        assertThat(events[0].fields).containsEntry("sampledThread", "\"analysis-1\" (javaThreadId = 12)")
        assertThat(events[0].fields).containsEntry("state", "\"STATE_RUNNABLE\"")
        assertThat(events[0].frames)
            .containsExactly("com.example.lint.checks.ApiDetector.visit", "com.example.LintTool.analyze", "java.lang.Thread.run")
            .inOrder()
        assertThat(events[1].frames.first()).isEqualTo("java.io.FileInputStream.readBytes")
        assertThat(events[2].frames.first()).isEqualTo("com.example.rules.LongMethod\$Visitor.visit")
    }

    @Test
    fun `skips other event types and incomplete events`() {
        assertThat(events(LISTING.lineSequence(), listOf("jdk.GCPhasePause")).single().fields).containsExactly("name", "\"pause\"")
        assertThat(events(sequenceOf("jdk.ExecutionSample {", "  state = \"x\""), SAMPLES).toList()).isEmpty()
        assertThat(events(sequenceOf("  state = \"x\"", "}"), SAMPLES).toList()).isEmpty()
    }

    @Test
    fun `extracts the quoted thread name from the thread field`() {
        assertThat(threadName("\"analysis-1\" (javaThreadId = 12)")).isEqualTo("analysis-1")
        assertThat(threadName("\"\"")).isEmpty()
        assertThat(threadName("N/A")).isNull()
        assertThat(threadName(null)).isNull()
    }

    @Test
    fun `selects threads by full name match and orders frames from outermost to innermost`() {
        val stacks = stacks(LISTING.lineSequence(), Regex("analysis-.*")).toList()

        assertThat(stacks).hasSize(3)
        assertThat(stacks[0])
            .containsExactly("java.lang.Thread.run", "com.example.LintTool.analyze", "com.example.lint.checks.ApiDetector.visit")
            .inOrder()
        assertThat(stacks(LISTING.lineSequence(), Regex("analysis")).toList()).isEmpty()
        assertThat(
            stacks(sequenceOf("jdk.ExecutionSample {", "  sampledThread = \"main\" (javaThreadId = 1)", "}"), Regex("main")).toList()
        ).isEmpty()
    }

    @Test
    fun `strips the method name to get the frame's class`() {
        assertThat(classOf("com.example.Main.main")).isEqualTo("com.example.Main")
        assertThat(classOf("(cut)")).isEqualTo("(cut)")
    }
}
