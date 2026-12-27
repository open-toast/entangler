package com.toasttab.entangler.regression

import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

private val COMMANDS = listOf("against-gradle", "shell-session", "agent-session")

class MainTest {
    @Test
    fun `registers all three regression commands`() {
        assertThat(regression().registeredSubcommandNames()).containsExactlyElementsIn(COMMANDS).inOrder()
    }

    @Test
    fun `each command's help describes it without running it`() {
        val described = COMMANDS.map { regression().test("$it --help") }

        assertThat(described.map { it.statusCode }).containsExactly(0, 0, 0)
        assertThat(described.map { it.stdout.lines().first() }.zip(COMMANDS).filterNot { (usage, name) -> name in usage }).isEmpty()
        assertThat(described[0].stdout).contains("What entangler says of a module's files")
        assertThat(described[1].stdout).contains("No model is called.")
        assertThat(described[2].stdout).contains("A real agent")
    }
}
