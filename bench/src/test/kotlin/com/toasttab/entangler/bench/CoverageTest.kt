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

package com.toasttab.entangler.bench

import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.client.Ran
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories

private const val TRACKED =
    "app/src/main/kotlin/A.kt\napp/src/main/kotlin/B.kt\napp/src/test/kotlin/ATest.kt\nlib/src/main/kotlin/C.kt\nbuild.kt\n"
private const val PRINTED =
    "app/src/main/kotlin/A.kt\n" +
        "  detekt     OK        3.5 ms    \n" +
        "  lint       SKIPPED   cached    no lint model for 12 files in 3 modules\n" +
        "  detekt-tr  DEGRADED  41.0 ms   sibling 7 not compiled\n" +
        "    4:1 NewApi: a finding\n" +
        "app/src/main/kotlin/B.kt\n" +
        "  detekt     OK        cached    \n" +
        "  lint       SKIPPED   cached    no lint model for 9 files in 1 modules\n"

class CoverageTest {
    @TempDir
    lateinit var temporary: Path

    private fun fake(): FakeWorker =
        FakeWorker(temporary.toRealPath().resolve("bench").createDirectories())

    @Test
    fun `groups tracked files by source set from the path and skips exclusions`() {
        val tracked = TRACKED.split("\n")

        assertThat(bySourceSet(tracked, emptyList()))
            .containsExactly(
                "main",
                listOf("app/src/main/kotlin/A.kt", "app/src/main/kotlin/B.kt", "lib/src/main/kotlin/C.kt"),
                "test",
                listOf("app/src/test/kotlin/ATest.kt"),
            )
        assertThat(bySourceSet(tracked, listOf("lib/", "app/src/test")).getValue("main")).hasSize(2)
        assertThat(bySourceSet(tracked, listOf("lib/", "app/src/test"))).doesNotContainKey("test")
    }

    @Test
    fun `counts outcomes per analyzer and groups reasons without their numbers`() {
        val tally = Tally()
        tally.add("main", PRINTED)
        tally.add("test", "  detekt     FAILED    1.0 ms    it broke\n")

        assertThat(tally.report(listOf("test", "main", "androidTest")))
            .containsExactly(
                "| Source set | Analyzer | OK | DEGRADED | SKIPPED | FAILED |",
                "|---|---|---|---|---|---|",
                "| test | detekt | 0 | 0 | 0 | 1 |",
                "| main | detekt | 2 | 0 | 0 | 0 |",
                "| main | lint | 0 | 0 | 2 | 0 |",
                "| main | detekt-tr | 0 | 1 | 0 | 0 |",
                "",
                "main detekt-tr DEGRADED x1: sibling N not compiled",
                "main lint SKIPPED x2: no lint model for N files in N modules",
                "test detekt FAILED x1: it broke",
            )
            .inOrder()
    }

    @Test
    fun `truncates reasons to 110 characters`() {
        val tally = Tally()
        tally.add("main", "  lint       FAILED    1.0 ms    " + "x".repeat(200))

        assertThat(tally.report(listOf("main")).last()).isEqualTo("main lint FAILED x1: " + "x".repeat(110))
    }

    @Test
    fun `checks a sample from each source set in batches`() {
        val fake = fake()
        val worktree = fake.files("A.kt")
        fake.runs = { command -> Ran(0, if (command.first() == "git") TRACKED else PRINTED, "") }

        val result =
            Coverage(fake.client)
                .test(listOf(worktree.toString(), "--sets", "main,test,androidTest", "--per-set", "2", "--batch", "1", "--exclude", "lib/"))

        assertThat(result.stdout.lines().take(5))
            .containsExactly(
                "main: 2 of 2 files",
                "test: 1 of 1 files",
                "androidTest: 0 of 0 files",
                "",
                "| Source set | Analyzer | OK | DEGRADED | SKIPPED | FAILED |"
            )
            .inOrder()
        assertThat(result.stdout)
            .contains("| main | lint | 0 | 0 | 4 | 0 |\n| main | detekt-tr | 0 | 2 | 0 | 0 |\n| test | detekt | 2 | 0 | 0 | 0 |")
        assertThat(result.stdout).endsWith("test lint SKIPPED x2: no lint model for N files in N modules\n")
        assertThat(fake.ran.first()).containsExactly("git", "-C", worktree.toString(), "ls-files", "*.kt").inOrder()
        val checks = fake.ran.drop(1)
        assertThat(checks.map { it.take(2) }.toSet()).containsExactly(listOf(fake.home.resolve("bin/entangle").toString(), "check"))
        assertThat(checks.map { it.drop(2) })
            .containsExactly(listOf("app/src/main/kotlin/A.kt"), listOf("app/src/main/kotlin/B.kt"), listOf("app/src/test/kotlin/ATest.kt"))
    }

    @Test
    fun `the same seed samples the same files`() {
        val fake = fake()
        val worktree = fake.files("A.kt")
        fake.runs = { command -> Ran(0, if (command.first() == "git") TRACKED else "", "") }

        repeat(2) { Coverage(fake.client).test(listOf(worktree.toString(), "--sets", "main", "--per-set", "1", "--seed", "3")) }

        assertThat(fake.ran[1]).isEqualTo(fake.ran[3])
        assertThat(fake.ran[1]).hasSize(3)
    }
}
