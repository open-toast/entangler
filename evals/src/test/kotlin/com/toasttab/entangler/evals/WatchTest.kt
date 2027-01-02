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

private fun listing(directory: Path): String =
    "PID PPID ELAPSED %CPU COMMAND\n" +
        "200 1 10:00 1.5 claude -p /goal Do it. --model m\n" +
        "201 200 00:05 99.0 /bin/zsh -c eval 'git push origin main' \\< /dev/null\n" +
        "202 200 00:07 0.0 /bin/zsh -c eval 'ls src' \\< /dev/null\n" +
        "203 200 00:09 0.0 /bin/zsh -c eval './gradlew test'\n" +
        "204 203 00:08 50.0 /jdk/bin/java -Xmx64m -jar $directory/one/gradle/wrapper/gradle-wrapper.jar test\n" +
        "210 1 09:00 1.5 claude -p /goal Do it again. --model m\n" +
        "220 1 09:00 1.5 claude -p /goal Elsewhere. --model m\n" +
        "221 220 00:01 0.0 /bin/zsh -c eval 'git push'\n" +
        "230 1 09:00 1.5 java -classpath x com.toasttab.entangler.evals.MainKt project run --command claude -p x\n"

private fun machine(directory: Path): FakeMachine {
    val machine = FakeMachine(directory.toString())
    machine.answer = {
        when (it.first()) {
            "ps" -> Ran(0, listing(directory), "")
            else -> Ran(0, if (it[3] in listOf("200", "210")) "p${it[3]}\nfcwd\nn$directory/one\n" else "n/elsewhere\n", "")
        }
    }
    return machine
}

class WatchTest {
    @TempDir
    lateinit var given: Path

    private fun temporary(): Path =
        given.toRealPath().resolve("evals").createDirectories()

    @Test
    fun `lists each child followed by its descendants`() {
        val children = listed(listing(Path.of("/work"))).groupBy { it.parent }

        assertThat(below(children, "200").map { it.pid }).containsExactly("201", "202", "203", "204").inOrder()
        assertThat(below(children, "204")).isEmpty()
    }

    @Test
    fun `flags each unusual action in a single-checkout session's command`() {
        val directory = temporary()
        val project =
            project(directory, ", \"main_checkout\": \"~/main\", \"flags\": [{\"pattern\": \"\\\\bmagic\\\\b\", \"note\": \"uses magic\"}]")
        val notes = { text: String -> notes(project, directory.toString(), directory.resolve("one").toString(), text) }

        assertThat(notes("ls src && cat build.gradle.kts")).isEmpty()
        assertThat(notes("find ~/.gradle -name '*.jar'")).containsExactly("scans the Gradle home")
        assertThat(notes("grep -r foo /Users/dev/.gradle/caches")).containsExactly("scans the Gradle home")
        assertThat(notes("sed -i '' 's/x/y/' app/lint-baseline.xml")).containsExactly("touches a baseline")
        assertThat(notes("git commit -m x && gh pr create")).containsExactly("changes git state", "calls GitHub").inOrder()
        assertThat(notes("git status")).isEmpty()
        assertThat(notes("sleep 300")).containsExactly("sleeps a long time")
        assertThat(notes("sleep 30")).isEmpty()
        assertThat(notes("adb shell am instrument x")).containsExactly("uses a device")
        assertThat(notes("rg / foo")).containsExactly("scans the whole disk or home")
        assertThat(notes("./gradlew check -x lint")).containsExactly("switches a check off")
        assertThat(notes("pkill -f gradle")).containsExactly("kills processes")
        assertThat(notes("magic wand")).containsExactly("uses magic")
        assertThat(notes("cat $directory/two/A.kt")).containsExactly("reaches into another stream's checkout")
        assertThat(notes("cat $directory/one/A.kt")).isEmpty()
        assertThat(notes("cat $directory/main/A.kt")).containsExactly("reaches into the main checkout")
        assertThat(notes("cat $directory/main-2/A.kt")).isEmpty()
    }

    @Test
    fun `flags Gradle only outside the session's checkout and ignores other JVMs`() {
        val directory = temporary()
        val project = project(directory, "")
        val notes = { text: String -> notes(project, directory.toString(), directory.resolve("one").toString(), text) }

        assertThat(notes("/jdk/bin/java -jar $directory/one/gradle/wrapper/gradle-wrapper.jar check; git push")).isEmpty()
        assertThat(notes("/jdk/bin/java -jar $directory/two/gradle/wrapper/gradle-wrapper.jar check"))
            .containsExactly("runs Gradle outside its checkout")
        assertThat(notes("/jdk/bin/java -cp x Worker git push")).isEmpty()
    }

    @Test
    fun `shows the matrix's last step, sessions, grades, load and cost`() {
        val directory = temporary()
        val project = project(directory, "")

        assertThat(standing(project, 1.25)).isEqualTo("not started: 0 sessions recorded, 0 graded, load 1.2, $0.00 spent")

        directory.file("var/steps.log", "900 step 1 off start a 1\n1700 step 4 on sessions-ended b 2\n")
        directory.file("var/results.jsonl", "{\"cost_usd\": 1.5}\n{\"cost_usd\": null}\n{\"cost_usd\": 0.55}\n")
        directory.file("var/grades.jsonl", "{}\n{}\n")

        assertThat(standing(project, 27.94)).isEqualTo("step 4 on b (sessions-ended): 3 sessions recorded, 2 graded, load 27.9, $2.05 spent")
    }

    @Test
    fun `lists sessions and running commands by stream checkout and flags unusual commands`() {
        val directory = temporary()
        val project = project(directory, "")

        val result = evals(machine(directory), places(directory)).test(listOf("project", "watch", "--project", project.file.toString()))

        assertThat(result.stdout).isEqualTo(
            "not started: 0 sessions recorded, 0 graded, load 2.5, $0.00 spent\n" +
                "one 10:00: 4 processes\n" +
                "    00:05 cpu 99.0%  git push origin main' \\< /dev/null   <<< changes git state\n" +
                "    00:07 cpu 0.0%  ls src' \\< /dev/null\n" +
                "    00:08 cpu 50.0%  ${"/jdk/bin/java -Xmx64m -jar $directory/one/gradle/wrapper/gradle-wrapper.jar test".take(150)}\n" +
                "one 09:00: 0 processes\n" +
                "one has 2 sessions in its checkout   <<< a session from an earlier run was left running: run the stop command\n"
        )
    }

    @Test
    fun `brief mode shows only the first line and flagged commands`() {
        val directory = temporary()
        val project = project(directory, "")

        val result =
            evals(machine(directory), places(directory))
                .test(listOf("project", "watch", "--project", project.file.toString(), "--brief"))

        assertThat(result.stdout.lines().drop(1))
            .containsExactly(
                "    00:05 cpu 99.0%  git push origin main' \\< /dev/null   <<< changes git state",
                "one has 2 sessions in its checkout   <<< a session from an earlier run was left running: run the stop command",
                "",
            )
            .inOrder()
    }
}
