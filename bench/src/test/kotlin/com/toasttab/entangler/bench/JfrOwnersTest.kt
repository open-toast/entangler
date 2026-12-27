package com.toasttab.entangler.bench

import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

private val LINT = Regex("LintBridge\\.analyze")
private val CHECKS = Regex("\\.lint\\.checks\\.")
private val RULES = Regex("\\.rules\\.")

private fun samples(): Sequence<List<String>> =
    stacks(LISTING.lineSequence(), Regex("analysis-.*"))

class JfrOwnersTest {
    @Test
    fun `uses the first matching pattern, then the outer class of its first matching frame`() {
        val frames = listOf("com.example.Bridge.run", "com.example.rules.LongMethod\$Visitor.visit", "com.example.lint.checks.ApiDetector.visit")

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
        assertThat(attribute(samples(), Regex("NoBridge"), listOf(CHECKS), null)).isEmpty()
    }

    @Test
    fun `excludes samples with a matching frame below the root`() {
        assertThat(attribute(samples(), LINT, listOf(CHECKS), Regex("FileInputStream"))).containsExactly("ApiDetector", 1)
        assertThat(attribute(samples(), LINT, listOf(CHECKS), Regex("Thread\\.run"))).hasSize(2)
    }

    @Test
    fun `lists owners by decreasing share of samples`() {
        assertThat(ownersReport("LintBridge.analyze", linkedMapOf("ApiDetector" to 1, NO_OWNER to 7), 30))
            .containsExactly("samples under LintBridge.analyze: 8", " 87.5%  (none)", " 12.5%  ApiDetector")
            .inOrder()
        assertThat(ownersReport("x", linkedMapOf("A" to 1, "B" to 3), 1)).containsExactly("samples under x: 4", " 75.0%  B").inOrder()
        assertThat(ownersReport("x", emptyMap(), 30)).containsExactly("samples under x: 1")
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
        val result = JfrOwners { LISTING.lineSequence() }.test(listOf("analysis-.*", "LintBridge", "Detector", "--without", "readBytes"))

        assertThat(result.stdout).isEqualTo("samples under LintBridge: 1\n100.0%  ApiDetector\n")
        assertThat(JfrOwners { emptySequence() }.test(listOf("analysis-.*", "LintBridge")).statusCode).isEqualTo(1)
    }
}
