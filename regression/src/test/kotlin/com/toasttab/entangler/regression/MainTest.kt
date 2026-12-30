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

package com.toasttab.entangler.regression

import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

private val COMMANDS = listOf("against-gradle", "shell-session", "agent-session", "extension")

private fun program() =
    regression { error("no command was run") }

class MainTest {
    @Test
    fun `provides all four regression commands`() {
        assertThat(program().registeredSubcommandNames()).containsExactlyElementsIn(COMMANDS).inOrder()
    }

    @Test
    fun `each command's help describes it without running it`() {
        val described = COMMANDS.map { program().test("$it --help") }

        assertThat(described.map { it.statusCode }).containsExactly(0, 0, 0, 0)
        assertThat(described.map { it.stdout.lines().first() }.zip(COMMANDS).filterNot { (usage, name) -> name in usage }).isEmpty()
        assertThat(described[0].stdout).contains("What entangler says of a module's files")
        assertThat(described[1].stdout).contains("No model is called.")
        assertThat(described[2].stdout).contains("A real agent")
        assertThat(described[3].stdout).contains("An analyzer the installation does not ship")
    }

    @Test
    fun `help lists the commands and what they run against`() {
        val described = program().test("--help")

        assertThat(described.statusCode).isEqualTo(0)
        assertThat(described.stdout).contains("Runs entangler against the to-do app, a small Android app")
        COMMANDS.forEach { assertThat(described.stdout).contains(it) }
    }

    @Test
    fun `status returns a nonzero exit code for an unknown harness and zero for help`() {
        assertThat(status(listOf("agent-session", "--harness", "none"))).isNotEqualTo(0)
        assertThat(status(listOf("against-gradle", "--help"))).isEqualTo(0)
    }
}
