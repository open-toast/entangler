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

import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

private val LINT = Regex("LintTool\\.analyze")
private val CHECKS = Regex("\\.lint\\.checks\\.")
private val RULES = Regex("\\.rules\\.")

private fun samples(): Sequence<List<String>> =
    stacks(LISTING.lineSequence(), Regex("analysis-.*"))

class JfrOwnersTest {
    @Test
    fun `uses the first matching pattern, then the outer class of its first matching frame`() {
        val frames = listOf("com.example.Tool.run", "com.example.rules.LongMethod\$Visitor.visit", "com.example.lint.checks.ApiDetector.visit")

        assertThat(owner(frames, listOf(CHECKS, RULES))).isEqualTo("ApiDetector")
        assertThat(owner(frames, listOf(RULES, CHECKS))).isEqualTo("LongMethod")
        assertThat(owner(frames, listOf(Regex("Nothing"), RULES))).isEqualTo("LongMethod")
        assertThat(owner(frames, listOf(Regex("Nothing")))).isEqualTo(NO_OWNER)
        assertThat(owner(emptyList(), listOf(RULES))).isEqualTo(NO_OWNER)
        assertThat(owner(listOf("com.example.rules.LongMethod.visit"), listOf(Regex("visit")))).isEqualTo(NO_OWNER)
    }

    @Test
    fun `counts samples by the owner of frames below the root`() {
        assertThat(attribute(samples(), LINT, listOf(CHECKS), null)).containsExactly("ApiDetector", 1, NO_OWNER, 1)
        assertThat(
            attribute(samples(), Regex("Thread\\.run"), listOf(CHECKS, RULES), null)
        ).containsExactly("ApiDetector", 1, NO_OWNER, 1, "LongMethod", 1)
        assertThat(attribute(samples(), Regex("NoTool"), listOf(CHECKS), null)).isEmpty()
    }

    @Test
    fun `excludes samples with a matching frame below the root`() {
        assertThat(attribute(samples(), LINT, listOf(CHECKS), Regex("FileInputStream"))).containsExactly("ApiDetector", 1)
        assertThat(attribute(samples(), LINT, listOf(CHECKS), Regex("Thread\\.run"))).hasSize(2)
    }

    @Test
    fun `lists owners by decreasing share of samples`() {
        assertThat(ownersReport("LintTool.analyze", linkedMapOf("ApiDetector" to 1, NO_OWNER to 7), 30))
            .containsExactly("samples under LintTool.analyze: 8", " 87.5%  (none)", " 12.5%  ApiDetector")
            .inOrder()
        assertThat(ownersReport("x", linkedMapOf("A" to 1, "B" to 3), 1)).containsExactly("samples under x: 4", " 75.0%  B").inOrder()
        assertThat(ownersReport("x", emptyMap(), 30)).containsExactly("samples under x: 0")
    }

    @Test
    fun `reads samples and prints their owners`() {
        val result = JfrOwners {
            LISTING.lineSequence()
        }.test(listOf("analysis-.*", "Thread\\.run", "\\.lint\\.checks\\.", "\\.rules\\.", "--rows", "2"))

        assertThat(result.stdout).isEqualTo("samples under Thread\\.run: 3\n 33.3%  ApiDetector\n 33.3%  (none)\n")
    }

    @Test
    fun `excludes samples matching --without`() {
        val result = JfrOwners { LISTING.lineSequence() }.test(listOf("analysis-.*", "LintTool", "Detector", "--without", "readBytes"))

        assertThat(result.stdout).isEqualTo("samples under LintTool: 1\n100.0%  ApiDetector\n")
        assertThat(JfrOwners { emptySequence() }.test(listOf("analysis-.*", "LintTool")).statusCode).isEqualTo(1)
    }
}
