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
import kotlin.io.path.createDirectories

private const val JAVA = "/jdk/bin/java --enable-native-access=ALL-UNNAMED -classpath /x/evals.jar com.toasttab.entangler.evals.MainKt project"

private fun listing(worktree: String): String =
    "PID PPID ELAPSED %CPU COMMAND\n" +
        "1 0 9:00 0.0 /sbin/launchd\n" +
        "50 1 9:00 0.0 /bin/zsh\n" +
        "100 50 0:01 0.0 $JAVA stop --project p.json\n" +
        "110 50 9:00 0.0 $JAVA steps --project p.json\n" +
        "111 110 9:00 0.0 $JAVA run --project p.json --stream one\n" +
        "112 111 8:00 5.0 claude -p /goal Do A. --model m\n" +
        "113 112 0:10 9.0 /bin/zsh -c ./gradlew test\n" +
        "120 1 8:00 5.0 claude -p /goal Elsewhere. --model m\n" +
        "121 120 0:10 9.0 /bin/zsh -c ls\n" +
        "130 1 8:00 5.0 /opt/codex exec --json --ephemeral\n" +
        "140 1 1:00 3.0 java -Dgradle.user.home=$worktree/../gradle/home-1 GradleDaemon\n" +
        "141 1 1:00 3.0 java -Dgradle.user.home=/other GradleDaemon\n" +
        "150 1 1:00 3.0 $JAVA report --project p.json\n" +
        "160 1 1:00 3.0 $JAVA stepsister\n"

class StopTest {
    @TempDir
    lateinit var given: Path

    private fun temporary(): Path =
        given.toRealPath().resolve("evals").createDirectories()

    @Test
    fun `selects matrix runners, checkout sessions, their descendants and Gradle daemons`() {
        val listing = listed(listing("/work/one"))
        val directories = mapOf("112" to "n/work/one", "120" to "n/elsewhere", "130" to "n/work/two/sub")

        val ending = ending(listing, "100", listOf("/work/one", "/work/two"), listOf("/work/one/../gradle/home-1")) { directories.getValue(it) }

        assertThat(ending).containsExactly("110", "111", "112", "113", "130", "140")
    }

    @Test
    fun `excludes the requesting process and its ancestors`() {
        val listing = listed(listing("/work/one"))

        assertThat(ending(listing, "113", emptyList(), emptyList()) { "" }).isEmpty()
        assertThat(ending(listing, "111", emptyList(), emptyList()) { "" }).containsExactly("112", "113")
    }

    @Test
    fun `stop kills the matrix processes and reports how many`() {
        val directory = temporary()
        val project = project(directory, "")
        val machine = FakeMachine(directory.toString())
        machine.answer = {
            when (it.first()) {
                "ps" -> Ran(0, listing(directory.resolve("one").toString()), "")
                "lsof" -> Ran(0, if (it[3] == "112") "p112\nfcwd\nn$directory/one\n" else "n/elsewhere\n", "")
                else -> Ran(0, "", "")
            }
        }

        val result = evals(machine, places(directory)).test(listOf("project", "stop", "--project", project.file.toString()))

        assertThat(result.stdout).isEqualTo("ended 4 processes\n")
        assertThat(machine.ran.filter { it.first() == "kill" }).containsExactly(
            listOf("kill", "-9", "110"),
            listOf("kill", "-9", "111"),
            listOf("kill", "-9", "112"),
            listOf("kill", "-9", "113"),
        )
    }
}
