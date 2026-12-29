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

package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.session.gradleAsked
import com.toasttab.entangler.session.gradleTaskPaths
import com.toasttab.entangler.session.gradleTasks
import org.junit.jupiter.api.Test
import java.nio.file.Path

private val WORK = Path.of("/work")

class GradleTasksTest {
    @Test
    fun `strips project paths from task names`() {
        val command =
            "./gradlew :sample:utils:spotlessApply :sample:utils:testDebugUnitTest " +
                "--tests 'com.example.sample.ledger.*' --no-watch-fs -q"

        assertThat(gradleTasks(command)).containsExactly("spotlessApply", "testDebugUnitTest").inOrder()
    }

    @Test
    fun `also lists tasks with the project paths used in the command`() {
        assertThat(gradleTaskPaths("./gradlew :app:lintDebug lint -x :app:detekt")).containsExactly(":app:lintDebug", "lint").inOrder()
    }

    @Test
    fun `skips option values and excluded tasks`() {
        val command = "cd /repo && ./gradlew --console plain spotlessApply check -x detekt 2>&1 | tail -5"

        assertThat(gradleTasks(command)).containsExactly("spotlessApply", "check").inOrder()
        assertThat(gradleTasks("./gradlew help --task detekt")).containsExactly("help")
    }

    @Test
    fun `ignores Gradle requests directed at another directory`() {
        assertThat(gradleTasks("./gradlew -p build-tools spotlessApply")).isEmpty()
        assertThat(gradleTasks("./gradlew --project-dir ../other detekt; ./gradlew lint")).containsExactly("lint")
    }

    @Test
    fun `collects tasks from every invocation in a command`() {
        assertThat(gradleTasks("gradle detekt; ./gradlew --no-daemon lint && echo done")).containsExactly("detekt", "lint").inOrder()
    }

    @Test
    fun `detects Gradle after an environment assignment, wrapper or opening parenthesis`() {
        assertThat(gradleTasks("GRADLE_OPTS=-Xmx2g timeout 600 ./gradlew detekt")).containsExactly("detekt")
        assertThat(gradleTasks("(cd /repo && /repo/gradlew lint)")).containsExactly("lint")
    }

    @Test
    fun `ignores Gradle inside quoted strings and heredocs`() {
        assertThat(gradleTasks("""claude -p "then run: ./gradlew :app:spotlessCheck :app:detekt ." --model x""")).isEmpty()
        assertThat(gradleTasks("git commit -m 'run ./gradlew detekt first'; echo ./gradlew lint")).isEmpty()
        assertThat(gradleTasks("cat > notes.md <<'EOF' && ./gradlew check\nrun\n./gradlew detekt\nEOF\n")).containsExactly("check")
    }

    @Test
    fun `finds no tasks in a command that only mentions Gradle files`() {
        assertThat(gradleTasks("cat build.gradle && ls gradle/ && git add settings.gradle.kts && cd gradle && pwd")).isEmpty()
    }

    @Test
    fun `recognizes a variable set to Gradle with or without options`() {
        assertThat(gradleTaskPaths("G=\"./gradlew --offline -q\"; \$G :orders:party-size:detekt")).containsExactly(":orders:party-size:detekt")
        assertThat(gradleTasks("export GRADLE=./gradlew && \${GRADLE} detekt lint")).containsExactly("detekt", "lint").inOrder()
        assertThat(gradleTasks("G=./gradlew\nG+=\" --continue\"\n\"\$G\" detekt; \$G lint")).containsExactly("lint")
        assertThat(gradleTasks("CMD='./gradlew spotlessCheck detekt'; \$CMD")).containsExactly("spotlessCheck", "detekt").inOrder()
    }

    @Test
    fun `expands the project path variable in a task name`() {
        val command = "P=:orders:party-size; ./gradlew \$P:spotlessCheck \"\$P:detekt\" \${P}:checkLint --continue"

        assertThat(gradleTaskPaths(command))
            .containsExactly(":orders:party-size:spotlessCheck", ":orders:party-size:detekt", ":orders:party-size:checkLint")
            .inOrder()
    }

    @Test
    fun `collects each task named in a for loop`() {
        val looped =
            "G=\"./gradlew -q\"; P=:orders:party-size; " +
                "for t in spotlessCheck detekt detektWithTypeResolution checkLint; do \$G \$P:\$t; done"
        val listed = "TASKS=\"detekt lint\"\nfor task in \$TASKS\ndo\n  ./gradlew \":app:\$task\" || exit 1\ndone 2>&1 | tail -20"
        val nested = "for m in :a :b; do for t in detekt lint; do ./gradlew \$m:\$t; done; done; ./gradlew \$m:\$t"

        assertThat(gradleTaskPaths(looped))
            .containsExactly(
                ":orders:party-size:spotlessCheck",
                ":orders:party-size:detekt",
                ":orders:party-size:detektWithTypeResolution",
                ":orders:party-size:checkLint",
            )
            .inOrder()
        assertThat(gradleTaskPaths(listed)).containsExactly(":app:detekt", ":app:lint").inOrder()
        assertThat(gradleTaskPaths(nested)).containsExactly(":a:detekt", ":a:lint", ":b:detekt", ":b:lint", ":b:lint").inOrder()
    }

    @Test
    fun `recognizes Gradle in the background, with log redirection or after a keyword`() {
        assertThat(
            gradleTasks("./gradlew :m:detekt :m:checkLint --continue > /tmp/gate.log 2>&1 &")
        ).containsExactly("detekt", "checkLint").inOrder()
        assertThat(gradleTasks("nohup ./gradlew detekt &> gate.log &\necho started")).containsExactly("detekt")
        assertThat(gradleTasks("(./gradlew lint >> lint.log 2>&1 &)")).containsExactly("lint")
        assertThat(gradleTasks("./gradlew >gate.log 2>&1 detekt </dev/null")).containsExactly("detekt")
        assertThat(gradleTasks("if ! ./gradlew detekt >&2; then echo failed; fi")).containsExactly("detekt")
        assertThat(gradleTasks("{ ./gradlew detekt \\\n  lint; } 2>&1 | tee gate.log")).containsExactly("detekt", "lint").inOrder()
        assertThat(gradleTasks("while ! ./gradlew detekt; do sleep 5; done")).containsExactly("detekt")
        assertThat(gradleTasks("diff <(./gradlew -q detekt 2>&1) expected.txt")).containsExactly("detekt")
        assertThat(gradleTasks("out=\$(./gradlew detekt 2>&1); echo \"\$(./gradlew lint)\" `./gradlew spotlessCheck`"))
            .containsExactly("detekt", "lint", "spotlessCheck")
    }

    @Test
    fun `finds tasks in a script the command writes with a here-document and runs`() {
        val script =
            "#!/bin/bash\nset -uo pipefail\n# then ./gradlew lint\nG=\"./gradlew --offline\"\nP=:orders:party-size\n" +
                "\$G \$P:spotlessApply \$P:spotlessCheck \$P:detekt \$P:detektWithTypeResolution \$P:projectHealth \$P:checkLint --continue\n"
        val written = "cat > final.sh <<'EOF'\n${script}EOF\nbash final.sh"
        val moved = "mkdir -p build && cd build && cat <<\"EOF\" >| ../gate.sh && chmod +x ../gate.sh && ../gate.sh\n./gradlew detekt\nEOF\n"
        val piped = "bash -eu -o pipefail << 'EOF'\n./gradlew detekt\nEOF\n"
        val unquoted = "cat > plain.sh <<-EOF\n\t./gradlew detekt\n\tEOF\nsh -x plain.sh > plain.log"

        val asked = gradleAsked(written, WORK) { null }

        assertThat(asked.tasks)
            .containsExactly("spotlessApply", "spotlessCheck", "detekt", "detektWithTypeResolution", "projectHealth", "checkLint")
            .inOrder()
        assertThat(asked.scripts.map { it.directory to it.text }).containsExactly(WORK to script)
        assertThat(gradleAsked(moved, WORK) { null }.scripts.map { it.directory }).containsExactly(WORK.resolve("build"))
        listOf(moved, piped, unquoted).forEach { assertThat(gradleAsked(it, WORK) { null }.tasks).containsExactly("detekt") }
    }

    @Test
    fun `reads tasks from a script relative to the working directory at invocation`() {
        val files =
            mapOf(
                WORK.resolve("build/final.sh") to "G=./gradlew\n\$G :app:detekt\n",
                WORK.resolve("x.sh") to "./gradlew lint\n",
                WORK.resolve("sub/gate") to "#!/usr/bin/env bash\n./gradlew spotlessCheck\n",
                Path.of("/scratch/final.sh") to "./gradlew checkLint\n",
            )
        val read = mutableListOf<Path>()
        val asked = { command: String -> gradleAsked(command, WORK) { file -> files[file.also(read::add)] }.paths }

        assertThat(asked("bash build/final.sh")).containsExactly(":app:detekt")
        assertThat(asked("sh ./x.sh 2>&1 | tail -30")).containsExactly("lint")
        assertThat(asked("chmod +x x.sh; ./x.sh > x.log 2>&1 &")).containsExactly("lint")
        assertThat(asked("cd sub && ./gate")).containsExactly("spotlessCheck")
        assertThat(asked("LOG=/tmp/gate.log; zsh /scratch/final.sh > \$LOG; tail \$LOG")).containsExactly("checkLint")
        assertThat(read)
            .containsExactly(
                WORK.resolve("build/final.sh"),
                WORK.resolve("x.sh"),
                WORK.resolve("x.sh"),
                WORK.resolve("sub/gate"),
                Path.of("/scratch/final.sh")
            )
            .inOrder()
    }

    @Test
    fun `skips scripts when it cannot tell what will run`() {
        val files = mapOf(WORK.resolve("final.sh") to "./gradlew detekt\n", WORK.resolve("tool") to "\u007fELF ./gradlew detekt\n")
        val asked = { command: String -> gradleAsked(command, WORK) { files[it] } }
        val commands =
            listOf(
                "bash missing.sh",
                "echo './gradlew lint' > final.sh; bash final.sh",
                "date | tee final.sh; bash final.sh",
                "date >> \"\$UNSET\"; bash final.sh",
                "cat >> final.sh <<'EOF'\n./gradlew lint\nEOF\nbash final.sh",
                "cat > final.sh <<EOF\n\$G detekt\nEOF\nbash final.sh",
                "if [ -n \"\$CI\" ]; then cat > final.sh <<'EOF'\n./gradlew lint\nEOF\nfi; bash final.sh",
                "cd \"\$ROOT\" && bash final.sh",
                "cd - && bash final.sh",
                "pushd sub; bash ../final.sh",
                "bash \$SCRIPT",
                "bash -c './gradlew detekt'",
                "bash -lc \"bash final.sh\" final.sh",
                "source final.sh",
                "./tool detekt",
                "cat final.sh",
            )

        commands.forEach { assertThat(asked(it).tasks).isEmpty() }
        assertThat(gradleAsked("bash final.sh", null) { files.getValue(WORK.resolve("final.sh")) }.tasks).isEmpty()
    }

    @Test
    fun `collects only unconditional Gradle calls from scripts`() {
        val script =
            "if ! ./gradlew spotlessCheck; then echo failed; fi\n" +
                "while ! ./gradlew detekt; do\n  ./gradlew clean\ndone\n" +
                "if [ -n \"\$FULL\" ]; then\n  ./gradlew lint\nelse ./gradlew help; fi\n" +
                "case \"\$1\" in\n  all) ./gradlew build ;;\nesac\n" +
                "./gradlew checkLint || ./gradlew --stop\n" +
                "cd app && ../gradlew projectHealth\n"

        val asked = gradleAsked("bash gate.sh; if true; then ./gradlew assemble; fi", WORK) { script }

        assertThat(asked.tasks).containsExactly("spotlessCheck", "detekt", "checkLint", "projectHealth", "assemble").inOrder()
    }

    @Test
    fun `omits scripts that request no Gradle tasks from the list of task sources`() {
        val files =
            mapOf(WORK.resolve("setup.sh") to "cd \"\$(dirname \"\$0\")\"\necho ready\n", WORK.resolve("gate.sh") to "./gradlew detekt\n")

        val asked = gradleAsked("./setup.sh && ./gradlew lint && ./gate.sh", WORK) { files[it] }

        assertThat(asked.tasks).containsExactly("lint", "detekt").inOrder()
        assertThat(asked.scripts.map { it.text }).containsExactly("./gradlew detekt\n")
    }

    @Test
    fun `skips nested scripts and reads at most eight scripts`() {
        val files =
            mapOf(
                WORK.resolve("outer.sh") to "./gradlew detekt\nbash inner.sh\n./inner.sh\n",
                WORK.resolve("inner.sh") to "./gradlew lint\n"
            )
        val many = (1..9).joinToString("; ") { "bash outer.sh" }

        assertThat(gradleAsked("bash outer.sh", WORK) { files[it] }.tasks).containsExactly("detekt")
        assertThat(gradleAsked(many, WORK) { files[it] }.scripts).hasSize(8)
    }

    @Test
    fun `ignores variables that may be unset or do not invoke Gradle`() {
        val commands =
            listOf(
                "G=\"git\"; \$G detekt",
                "TOOL=./gradle-profiler; \$TOOL detekt",
                "\$G :app:detekt",
                "./gradlew \$P:detekt \$1 \${TASK:-detekt} \$@",
                "P=\$(cat module.txt); ./gradlew \$P:detekt",
                "G=`which gradle`; \$G detekt",
                "if [ -n \"\$CI\" ]; then G=./gradlew; fi; \$G detekt",
                "[ -x ./gradlew ] || G=gradle; \$G detekt",
                "G=./gradlew; unset G; \$G detekt",
                "G=./gradlew; read -r G; \$G detekt",
                "(G=./gradlew); \$G detekt",
                "G=./gradlew | cat; \$G detekt",
                "G=./gradlew & \$G detekt",
                "G=(./gradlew --offline); \"\${G[@]}\" detekt",
                "G=./gradlew; G+=\$SUFFIX; \$G detekt",
                "case \$1 in a) G=./gradlew ;; esac; \$G detekt",
                "G=./gradlew; echo \$G detekt; echo '\$G detekt'",
            )

        commands.forEach { assertThat(gradleTasks(it)).isEmpty() }
    }

    @Test
    fun `ignores conditional loops and loops with unknown values`() {
        val commands =
            listOf(
                "for t in \$(cat tasks.txt); do ./gradlew \$t; done",
                "for t in \$TASKS; do ./gradlew \$t; done",
                "for t; do ./gradlew \$t; done",
                "for ((i = 0; i < 2; i++)); do ./gradlew \$i; done",
                "for t in detekt lint; do ./gradlew \$t",
                "if true; then for t in detekt lint; do ./gradlew \$t; done; fi",
                "for t in detekt lint; do echo ./gradlew \$t; done",
                "for t in ${(1..65).joinToString(" ") { "t$it" }}; do ./gradlew \$t; done",
            )
        val deep = (1..4).joinToString(" ") { "for v$it in ${(1..9).joinToString(" ")}; do" } + " ./gradlew detekt; " + "done; ".repeat(4)

        commands.forEach { assertThat(gradleTasks(it)).isEmpty() }
        assertThat(gradleTasks(deep)).isEmpty()
        assertThat(gradleTasks("while read -r t; do ./gradlew \$t detekt; done < tasks.txt")).containsExactly("detekt")
    }

    @Test
    fun `ignores excluded tasks, task names in messages and searches for task names`() {
        assertThat(gradleTasks("./gradlew test -x detekt -x :detekt-rules:test --exclude-task lint")).containsExactly("test")
        assertThat(gradleTasks("git commit -m \"fix what :app:detekt and ./gradlew lint report\"")).isEmpty()
        assertThat(gradleTasks("echo \"then run \$G :app:detekt\" # ./gradlew detekt")).isEmpty()
        assertThat(gradleTasks("echo \"running \\\"./gradlew detekt\\\" costs \$ 5\" \$")).isEmpty()
        assertThat(gradleTasks("grep -rn detekt build.gradle.kts | head; rg 'gradlew detekt' docs")).isEmpty()
        assertThat(gradleTasks("./gradlew tasks --all | grep detekt")).containsExactly("tasks")
        assertThat(gradleTasks("run() { ./gradlew \"\$@\"; }; run detekt; echo lint | xargs ./gradlew; eval \"./gradlew lint\"")).isEmpty()
        assertThat(gradleTasks("./gradlew :app:{detekt,lint} 'spotless*'; bash ~/final.sh")).isEmpty()
        assertThat(gradleTasks("./gradlew -p build-logic \$P:detekt; P=:app")).isEmpty()
    }

    @Test
    fun `ignores tasks in commands with unterminated constructs`() {
        val commands =
            listOf(
                "./gradlew detekt; echo 'unfinished",
                "./gradlew detekt; echo \"unfinished",
                "./gradlew detekt; echo \$(date",
                "./gradlew detekt; echo `date",
                "./gradlew detekt; echo \${HOME",
                "./gradlew detekt; cat <<EOF\nunfinished",
                "./gradlew detekt; cat <<EOF",
            )

        commands.forEach { assertThat(gradleTasks(it)).isEmpty() }
        assertThat(gradleTasks("./gradlew detekt \\")).containsExactly("detekt")
    }
}
