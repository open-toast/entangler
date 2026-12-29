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

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

private const val SESSION =
    """{"run":"t-claude-m-on-9","stream":"one","task":"t","level":"easy","kind":"move","harness":"claude","model":"m",""" +
        """"arm":"on","seconds":12.3,""" +
        """"cost_usd":1.25,"tokens":{"input":6,"output":15},"turns":7,"shell_commands":2,"gradle_runs":2,"gradle_seconds":4.3,""" +
        """"gradle_commands":["./gradlew a"],"exit":0,"errors":"","ran":true,"""
private const val GRADED =
    """"shape_passes":true,"shape_note":{"missing":[],"present":[],"kept":[]},"tests_before":1,"tests_after":2,"files_changed":3,""" +
        """"checks":{"lint":{"passes":false,"seconds":7.1,"failed":[":m:lint"],"note":"x"}},"passes":false"""
private const val HOOKS =
    """{"hooks":3,"hook_seconds":0.004,"analyses":3,"analyses_cached":1,"analysis_seconds":2.501,"findings_told":2,"stops_held":1}"""
private const val JUDGED =
    """{"run":"r","pass":1,"judge":"j","access":"checkout","diff_bytes":10,"truncated":false,"cost_usd":0.5,""" +
        """"correctness":4,"completeness":5,"idiom":3,"scope":4,"tests":2,"overall":4,"suppressions":1,"defect":"d","reason":"because"}"""
private val CHECK = Check(false, 7.1, listOf(":m:lint"), "x")
private val NOTE = ShapeNote(emptyList(), emptyList(), emptyList())
private val ROW =
    ResultRow(
        run = "t-claude-m-on-9",
        stream = "one",
        task = "t",
        level = "easy",
        kind = json("""{"kind": "move"}""").getValue("kind"),
        harness = "claude",
        model = "m",
        arm = "on",
        seconds = 12.3,
        cost = 1.25,
        tokens = mapOf("input" to 6L, "output" to 15L),
        turns = 7,
        shells = 2,
        gradleRuns = 2,
        gradleSeconds = 4.3,
        gradleCommands = listOf("./gradlew a"),
    )

class RecordsTest {
    @TempDir
    lateinit var given: Path

    @Test
    fun `reads matching rows in order and returns no rows for a missing file`() {
        val lines = listOf("""{"run": "a"}""", "not JSON", """{"run": "b", "turns": "many"}""", """{"run": "c"}""")
        val file = given.file("results.jsonl", lines.joinToString("\n"))

        assertThat(rows<ResultRow>(file).map { it.run }).containsExactly("a", "c").inOrder()
        assertThat(rows<ResultRow>(given.resolve("absent.jsonl"))).isEmpty()
    }

    @Test
    fun `writes the session grade before entangler's activity`() {
        val row =
            ROW.copy(
                shapePasses = true,
                shapeNote = NOTE,
                testsBefore = 1,
                testsAfter = 2,
                filesChanged = 3,
                checks = mapOf("lint" to CHECK),
                passes = false,
                entangler = InHooks(3, 0.004, 3, 1, 2.501, 2, 1),
            )

        assertThat(line(row)).isEqualTo("$SESSION$GRADED,\"entangler\":$HOOKS}")
        assertThat(row<ResultRow>(line(row))).isEqualTo(row)
    }

    @Test
    fun `marks pending grades as deferred and writes nulls for absent entangler data or unknown cost`() {
        val row = ROW.copy(kind = ROW.kind, cost = null, deferred = true, testsBefore = 4)
        val start = SESSION.replace(""""cost_usd":1.25""", """"cost_usd":null""")

        assertThat(line(row)).isEqualTo("$start\"deferred\":true,\"tests_before\":4,\"entangler\":null}")
        assertThat(line(ResultRow("r"))).contains(""""kind":null""")
    }

    @Test
    fun `defaults missing session fields and returns null for invalid session records`() {
        val read = row<ResultRow>("""{"run": "a", "turns": 3, "left over": 1}""")

        assertThat(read).isEqualTo(ResultRow("a", turns = 3))
        assertThat(read?.ran).isTrue()
        assertThat(row<ResultRow>("""{"run": "a", "turns": "many"}""")).isNull()
        assertThat(row<ResultRow>("not JSON")).isNull()
    }

    @Test
    fun `uses defaults for missing fields in InHooks, Check, QualityGrade and Timed records`() {
        assertThat(row<InHooks>("""{"hooks": 3}""")).isEqualTo(InHooks(hooks = 3))
        assertThat(row<Check>("""{"passes": true}""")).isEqualTo(Check(passes = true))
        assertThat(row<QualityGrade>("""{"run": "r", "overall": 4}""")).isEqualTo(QualityGrade(run = "r", overall = 4))
        assertThat(row<Timed>("""{"at": 1.5}""")).isEqualTo(Timed(at = 1.5))
    }

    @Test
    fun `writes run last in a grade and includes git's error when a change fails to apply`() {
        val grade = Grade(true, NOTE, 1, 2, 3, mapOf("lint" to CHECK), false, "r")

        assertThat(line(grade)).isEqualTo("{$GRADED,\"run\":\"r\"}")
        assertThat(row<Grade>(line(grade))).isEqualTo(grade)
        assertThat(line(Unapplied(false, "no", emptyMap(), false, "r")))
            .isEqualTo("""{"passes":false,"apply_error":"no","checks":{},"shape_passes":false,"run":"r"}""")
        assertThat(row<Grade>(line(Unapplied(false, "no", emptyMap(), false, "r")))?.failing()).containsExactly("shape")
    }

    @Test
    fun `preserves quality grade field order and reads the grade back`() {
        val grade = QualityGrade("r", 1, "j", "checkout", 10, false, 0.5, 4, 5, 3, 4, 2, 4, 1, "d", "because")

        assertThat(line(grade)).isEqualTo(JUDGED)
        assertThat(row<QualityGrade>(JUDGED)).isEqualTo(grade)
        assertThat(grade.dimensions).containsExactly(4, 5, 3, 4, 2).inOrder()
    }
}
