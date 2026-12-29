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

import com.google.common.truth.Truth.assertWithMessage
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.TestMethodOrder
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.io.PrintStream
import java.nio.file.Path

private const val LIVE_PORT = "47912"
private val environment: Map<String, String> = System.getenv()
private val home: String = System.getProperty("user.home")
private val installation: Path = Path.of(System.getProperty("entangler.installation"))
private val llmposter: Path? = System.getProperty("entangler.llmposter")?.let(Path::of)

private fun require(lacking: List<String>) {
    val port = environment["ENTANGLER_PORT"]
    check(port != null && port != LIVE_PORT) { "the regression suite runs a worker on a port of its own: run it through Gradle" }
    if (environment["CI"].isNullOrEmpty()) {
        assumeTrue(lacking.isEmpty()) { "skipped, because this machine lacks what the command needs: $lacking" }
    }
    check(lacking.isEmpty()) { "this machine lacks what the command needs: $lacking" }
}

private fun run(vararg arguments: String): List<DynamicTest> {
    val printed = ByteArrayOutputStream()
    val shown = System.out
    val errors = System.err
    System.setOut(PrintStream(Both(shown, printed), true))
    System.setErr(PrintStream(Both(errors, printed), true))
    val status =
        try {
            status(arguments.toList())
        } finally {
            System.setOut(shown)
            System.setErr(errors)
        }
    val output = printed.toString()
    val checked =
        outcomes(output).map { outcome ->
            dynamicTest(outcome.what) { assertWithMessage(outcome.detail).that(outcome.held).isTrue() }
        }
    return checked + dynamicTest("${arguments.first()} ended with everything held") { assertWithMessage(output).that(status).isEqualTo(0) }
}

private class Both(
    private val first: OutputStream,
    private val second: OutputStream
) : OutputStream() {
    override fun write(byte: Int) {
        first.write(byte)
        second.write(byte)
    }

    override fun flush() {
        first.flush()
        second.flush()
    }
}

@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class RegressionProgramsTest {
    @TestFactory
    @Order(1)
    fun `entangler and Gradle report the same findings for the to-do app's files`(): List<DynamicTest> {
        require(listOfNotNull(lackingSdk(environment, home)))
        return run("against-gradle")
    }

    @TestFactory
    @Order(2)
    fun `reports analyzer findings when a shell command edits another worktree`(): List<DynamicTest> {
        require(listOfNotNull(lackingSdk(environment, home)))
        return run("shell-session")
    }

    @TestFactory
    @Order(3)
    fun `an installed extension analyzes files and reports findings from its own class loader`(): List<DynamicTest> {
        require(listOfNotNull(lackingSdk(environment, home)))
        return run("extension")
    }

    @TestFactory
    @Order(4)
    fun `a scripted Claude Code session gets findings and leaves the file passing`(): List<DynamicTest> {
        require(lacking(environment, home, llmposter))
        return run(
            "agent-session",
            "--scripted",
            llmposter.toString(),
            "--transcript",
            installation.resolve("var/agent-session.jsonl").toString()
        )
    }

    @TestFactory
    @Order(5)
    fun `scripted pi session gets findings and leaves the file passing`(): List<DynamicTest> {
        require(listOfNotNull(lackingSdk(environment, home)) + lackingScriptedPi(environment, llmposter))
        return run(
            "agent-session",
            "--harness",
            "pi",
            "--scripted",
            llmposter.toString(),
            "--transcript",
            installation.resolve("var/agent-session-pi.jsonl").toString()
        )
    }

    @TestFactory
    @Order(6)
    fun `scripted OpenCode session gets findings and leaves the file passing`(): List<DynamicTest> {
        require(listOfNotNull(lackingSdk(environment, home)) + lackingScriptedOpenCode(environment, llmposter))
        return run(
            "agent-session",
            "--harness",
            "opencode",
            "--scripted",
            llmposter.toString(),
            "--transcript",
            installation.resolve("var/agent-session-opencode.jsonl").toString()
        )
    }

    companion object {
        @JvmStatic
        @AfterAll
        fun stop() {
            ProcessBuilder(installation.resolve("bin/entangle").toString(), "stop").inheritIO().start().waitFor()
        }
    }
}
