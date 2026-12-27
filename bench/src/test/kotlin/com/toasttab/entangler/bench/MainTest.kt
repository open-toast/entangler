package com.toasttab.entangler.bench

import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class MainTest {
    @Test
    fun `registers a command for each benchmark`() {
        val result = bench(FakeWorker().client) { emptySequence() }.test("--help")

        assertThat(result.statusCode).isEqualTo(0)
        assertThat(
            Regex("^ {2}([a-z-]+) ", RegexOption.MULTILINE).findAll(result.stdout.substringAfter("Commands:")).map {
                it.groupValues[1]
            }.toList()
        )
            .containsExactly(
                "analyzers",
                "burst",
                "consistency",
                "coverage",
                "cycle",
                "git",
                "hooks",
                "idle",
                "jfr-owners",
                "jfr-tree",
                "load",
                "locks",
                "pulse",
                "rules",
                "threads",
            ).inOrder()
    }

    @Test
    fun `passes input lines to the command`() {
        val result = bench(FakeWorker().client) { LISTING.lineSequence() }.test(listOf("jfr-owners", "main", "Main", "example"))

        assertThat(result.stdout).isEqualTo("samples under Main: 1\n100.0%  (none)\n")
    }

    @Test
    fun `rejects unknown commands`() {
        assertThat(bench(FakeWorker().client) { emptySequence() }.test("nothing").statusCode).isEqualTo(1)
    }
}
