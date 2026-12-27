package com.toasttab.entangler.evals

import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class MainTest {
    @TempDir
    lateinit var given: Path

    private fun temporary(): Path =
        Files.createTempDirectory(given.toRealPath(), "evals")

    private fun help(vararg words: String): String {
        val home = temporary()
        return evals(FakeMachine(home.toString()), places(home)).test(words.toList() + "--help").stdout
    }

    @Test
    fun `help lists run, report and quality for the to-do app followed by the project command group`() {
        val commands = help().substringAfter("Commands:").lines().mapNotNull { Regex("^  (\\w+) ").find(it)?.groupValues?.get(1) }

        assertThat(commands).containsExactly("run", "report", "quality", "project").inOrder()
    }

    @Test
    fun `lists all project subcommands in help`() {
        val commands = help("project").substringAfter("Commands:").lines().mapNotNull { Regex("^  (\\w+) ").find(it)?.groupValues?.get(1) }

        assertThat(commands).containsExactly("run", "report", "quality", "homes", "steps", "stop", "watch").inOrder()
    }
}
