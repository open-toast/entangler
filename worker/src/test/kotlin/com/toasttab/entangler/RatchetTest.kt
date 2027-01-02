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
import com.toasttab.entangler.analyzer.api.Formatting
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.Verdict
import com.toasttab.entangler.analyzer.spotless.SpotlessAnalyzer
import com.toasttab.entangler.workspace.git
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private const val OLD = "src/main/kotlin/Old.kt"
private const val EXCUSED = "src/main/kotlin/Excused.kt"
private const val ADDED = "src/main/kotlin/Added.kt"
private const val KEPT = "src/main/kotlin/kept/Kept.kt"
private val LONG = "val text = \"${"a".repeat(60)}\"\n"
private val LONGER = "${LONG}val more = 1\n"
private const val TOO_LONG = "standard:max-line-length"
private const val TORN = "src/main/kotlin/Torn.kt"
private const val CONFLICT = "<<<<<<< ours\nval one = 1\n=======\nval one = 2\n>>>>>>> theirs\n"

private const val RATCHETED = """

spotless {
    ratchetFrom 'base'
    kotlin {
        suppressLintsFor {
            step = 'ktlint'
            shortCode = '$TOO_LONG'
            path = '$EXCUSED'
        }
        suppressLintsFor {
            step = 'ktlint'
            path = '$TORN'
        }
    }
}
"""

private fun ratcheted(directory: Path): FormattedRepository {
    val build = FormattedBuild(directory, RULES, more = RATCHETED)
    listOf(OLD, EXCUSED).forEach { build.root.resolve(it).writeText(LONG) }
    return FormattedRepository(build, "base", "src/main/kotlin/kept/")
}

private fun FormattedRepository.verdict(relPath: String, content: String): Verdict =
    assertInstanceOf(Plan.Run::class.java, SpotlessAnalyzer(host).plan(target(worktree, relPath, content))).body()

private fun FormattedRepository.rules(relPath: String, content: String): List<String> =
    verdict(relPath, content).findings.map { it.rule }

class RatchetTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `matches the Spotless check task for each file when ratcheting from a commit`() {
        val repository = ratcheted(temporary)
        val root = repository.build.root

        val untouched = gradleOf(root, "spotlessCheck").build().output
        val first = repository.verdict(OLD, LONG)
        val formatted = SpotlessAnalyzer(repository.host).format(repository.target(repository.worktree, OLD, LONG))
        root.resolve(KEPT).parent.createDirectories()
        val ignored = repository.rules(KEPT, LONG)
        val excused = repository.verdict(EXCUSED, LONGER)
        val torn = repository.verdict(TORN, CONFLICT)
        val lenient = gradleOf(root, "spotlessCheck").build().output
        val changed = repository.verdict(OLD, LONGER)
        val added = repository.verdict(ADDED, LONG)
        val strict = gradleOf(root, "spotlessCheck").buildAndFail().output
        git(root, listOf("add", "."))
        git(root, listOf("commit", "--quiet", "-m", "changed"))
        val committed = repository.verdict(OLD, LONGER)

        assertThat(untouched).doesNotContain(TOO_LONG)
        assertThat(first.findings).isEmpty()
        assertThat(first.whole).isFalse()
        assertThat(assertInstanceOf(Formatting.Done::class.java, formatted).content).isEqualTo(LONG)
        assertThat(ignored).isEmpty()
        assertThat(excused.findings).isEmpty()
        assertThat(excused.whole).isTrue()
        assertThat(torn.outcome).isEqualTo(Outcome.OK)
        assertThat(torn.findings).isEmpty()
        assertThat(lenient).doesNotContain(TOO_LONG)
        assertThat(changed.findings.map { it.rule to it.line }).containsExactly(TOO_LONG to 1)
        assertThat(changed.whole).isTrue()
        assertThat(added.findings.map { it.rule }).containsExactly(TOO_LONG)
        assertThat(strict).contains("Old.kt")
        assertThat(strict).contains("Added.kt")
        assertThat(strict).doesNotContain("Excused.kt")
        assertThat(strict).doesNotContain("Kept.kt")
        assertThat(committed.findings.map { it.rule }).containsExactly(TOO_LONG)
    }
}
