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

package com.toasttab.entangler.evals

import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.client.Ran
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createDirectories
import kotlin.io.path.readText

private fun daemons(directory: Path): String =
    "PID PPID ELAPSED %CPU COMMAND\n300 1 01:00 3.0 java -Dgradle.user.home=$directory/gradle/home-1 GradleDaemon\n" +
        "301 1 01:00 3.0 java GradleDaemon\n"

class StepsTest {
    @TempDir
    lateinit var given: Path

    private fun temporary(name: String = "evals"): Path =
        given.toRealPath().resolve(name).createDirectories()

    @Test
    fun `runs tasks without entangler then with it on each repeat`() {
        val steps = steps(project(temporary("repeated"), ", \"repeats\": 2"))

        assertThat(steps.take(5))
            .containsExactly(
                Step(1, 1, "a", "off"),
                Step(2, 1, "a", "on"),
                Step(3, 1, "b", "off"),
                Step(4, 1, "b", "on"),
                Step(5, 2, "a", "off"),
            )
            .inOrder()
        assertThat(steps).hasSize(8)
        assertThat(steps(project(temporary(), ""))).hasSize(4)
    }

    @Test
    fun `parses step notes from log lines and returns null for malformed lines`() {
        assertThat(StepNote.parse("900 step 1 off start a 2")).isEqualTo(StepNote(900, 1, "off", "start", "a", 2))
        assertThat(StepNote.parse(" 900  step 1 off start a")).isEqualTo(StepNote(900, 1, "off", "start", "a", null))
        assertThat(StepNote.parse("900 step 1 off start")).isNull()
        assertThat(StepNote.parse("soon step 1 off start a 2")).isNull()
        assertThat(StepNote.parse("900 step one off start a 2")).isNull()
        assertThat(StepNote.parse("")).isNull()
    }

    @Test
    fun `runs each step on all streams before grading and logs the step`() {
        val directory = temporary()
        val project = project(directory, "")
        val machine = FakeMachine(directory.toString())
        machine.answer = { if (it.first() == "ps") Ran(0, daemons(directory), "") else Ran(0, "", "") }

        val result =
            evals(machine, places(directory))
                .test(listOf("project", "steps", "--project", project.file.toString(), "--first", "2", "--last", "3"))

        val runner = listOf("project", "run", "--project", project.file.toString(), "--stream")
        assertThat(result.stderr).isEmpty()
        assertThat(machine.started)
            .containsExactly(
                runner + listOf("one", "--tasks", "a", "--arms", "on", "--defer-grading"),
                runner + listOf("two", "--tasks", "a", "--arms", "on", "--defer-grading"),
                runner + listOf("one", "--grade-pending"),
                runner + listOf("two", "--grade-pending"),
                runner + listOf("one", "--tasks", "b", "--arms", "off", "--defer-grading"),
                runner + listOf("two", "--tasks", "b", "--arms", "off", "--defer-grading"),
                runner + listOf("one", "--grade-pending"),
                runner + listOf("two", "--grade-pending"),
            )
            .inOrder()
        assertThat(project.variable.resolve("steps.log").readText()).isEqualTo(
            "$NOW step 2 on start a 1\n$NOW step 2 on sessions-ended a 1\n$NOW step 2 on graded a 1\n" +
                "$NOW step 3 off start b 1\n$NOW step 3 off sessions-ended b 1\n$NOW step 3 off graded b 1\n"
        )
        assertThat(project.variable.resolve("load.log").readText()).isEqualTo("$NOW 2.50\n")
        assertThat(machine.pauses).containsExactly(Duration.ofSeconds(3))
    }

    @Test
    fun `restores all checkouts and stops the streams' Gradle daemons before the first step`() {
        val directory = temporary()
        val project = project(directory, "")
        val machine = FakeMachine(directory.toString())
        machine.answer = { if (it.first() == "ps") Ran(0, daemons(directory), "") else Ran(0, "", "") }

        evals(machine, places(directory)).test(listOf("project", "steps", "--project", project.file.toString(), "--last", "0"))

        assertThat(machine.ran.filter { it.first() == "git" }.map { it[2].substringAfterLast("/") to it[3] })
            .containsExactly("one" to "reset", "one" to "clean", "two" to "reset", "two" to "clean")
            .inOrder()
        assertThat(machine.ran.last()).containsExactly("kill", "300").inOrder()
        assertThat(machine.started).isEmpty()
    }

    @Test
    fun `stops the matrix before grading a step if any session fails`() {
        val directory = temporary()
        val project = project(directory, "")
        val machine = FakeMachine(directory.toString())
        machine.exits = { if ("two" in it) 1 else 0 }

        val result = evals(machine, places(directory)).test(listOf("project", "steps", "--project", project.file.toString()))

        assertThat(result.statusCode).isEqualTo(1)
        assertThat(result.stderr).isEqualTo("step 1 stopped: {'two': 1}\n")
        assertThat(machine.started).hasSize(2)
        assertThat(project.variable.resolve("steps.log").readText()).isEqualTo("$NOW step 1 off start a 1\n$NOW step 1 off sessions-ended a 1\n")
    }
}
