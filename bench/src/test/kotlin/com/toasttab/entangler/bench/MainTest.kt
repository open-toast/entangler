package com.toasttab.entangler.bench

import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class MainTest {
    @TempDir
    lateinit var temporary: Path

    private fun fake(): FakeWorker =
        FakeWorker(Files.createTempDirectory(temporary.toRealPath(), "bench"))

    @Test
    fun `registers a command for each benchmark`() {
        val result = bench(fake().client) { emptySequence() }.test("--help")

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
                "rules",
                "threads",
            ).inOrder()
    }

    @Test
    fun `passes input lines to the command`() {
        val result = bench(fake().client) { LISTING.lineSequence() }.test(listOf("jfr-owners", "main", "Main", "example"))

        assertThat(result.stdout).isEqualTo("samples under Main: 1\n100.0%  (none)\n")
    }
}
