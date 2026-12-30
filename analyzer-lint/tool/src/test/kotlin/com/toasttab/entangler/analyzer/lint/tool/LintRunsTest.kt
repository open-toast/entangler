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

package com.toasttab.entangler.analyzer.lint.tool

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.lint.tool.gathered.GatheringChecks
import com.toasttab.entangler.analyzer.lint.tool.resolved.ResolvingChecks
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText

private val NAMING =
    """
    val probedNames =
        listOf(
            "planted/Backported",
            "planted/Later",
        )
    """.trimIndent() + "\n"

private val CALLING =
    """
    class ProbedBox {
        fun probedSize(): Int = 1
    }

    fun probedUse(box: ProbedBox): Int = box.probedSize()
    """.trimIndent() + "\n"

private val ANNOTATED =
    """
    @Deprecated("probed")
    class ProbedLeaf
    """.trimIndent() + "\n"

class LintRunsTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `lint checks see desugared APIs and reread the lists only when the file paths change`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), ResolvingChecks::class.java)
        val file = root.resolve("app/src/main/kotlin/Probed.kt")
        val first = root.resolve("first.txt").also { it.writeText("planted/Backported\n") }
        val second = root.resolve("second.txt").also { it.writeText("planted/Later\n") }

        val told =
            withLint { half ->
                val none = half.lintMain(root, checks, file, NAMING)
                val listed = half.lintMain(root, checks, file, NAMING, backported = listOf(first))
                first.writeText("planted/Later\n")
                val kept = half.lintMain(root, checks, file, NAMING, backported = listOf(first))
                val other = half.lintMain(root, checks, file, NAMING, backported = listOf(second))
                listOf(none, listed, kept, other).map { told(it, "NamesDesugared") }
            }

        assertThat(told)
            .containsExactly(
                emptyList<String>(),
                listOf("3 planted/Backported is desugared"),
                listOf("3 planted/Backported is desugared"),
                listOf("4 planted/Later is desugared"),
            )
            .inOrder()
    }

    @Test
    fun `lint reads the file from memory and honors its suppression annotation`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), ResolvingChecks::class.java)
        val file = root.resolve("app/src/main/kotlin/Probed.kt")

        val (checked, skipped) =
            withLint { half ->
                half.lintMain(root, checks, file, ANNOTATED) to
                    half.lintMain(root, checks, file, ANNOTATED, listOf("--skip-annotated", "kotlin.Deprecated"))
            }

        assertThat(told(checked, "FollowsSupertypes")).containsExactly("2 ProbedLeaf > Object, runs false, defaults false, beside []")
        assertThat(skipped.findings).isEmpty()
        assertThat(skipped.outcome.toString()).isEqualTo("TOLD")
    }

    @Test
    fun `returns no result when lint rejects the command line`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), ResolvingChecks::class.java)
        val file = root.resolve("app/src/main/kotlin/Probed.kt")

        val refused =
            assertThrows<IllegalStateException> {
                withLint { it.lintMain(root, checks, file, NAMING, listOf("--no-such-option")) }
            }

        assertThat(refused).hasMessageThat().isEqualTo("lint did not analyze the in-memory content")
    }

    @Test
    fun `lint reports a failure in the other file when denied access to it during analysis`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), ResolvingChecks::class.java)
        val file = root.resolve("app/src/main/kotlin/Probed.kt")
        val other = root.resolve("app/src/main/kotlin/Other.kt")

        val reply =
            withLint { half ->
                half.lintMain(root, checks, file, NAMING)
                other.writeText("class Other\n")
                half.lintMain(root, checks, file, NAMING, others = listOf(other))
            }

        val failures = reply.findings.filter { it.rule == "LintError" }
        assertThat(failures.map { it.file }).containsExactly(other.toString())
        assertThat(failures.single().message).contains("lint asked for $other, which is not the file under analysis")
    }

    @Test
    fun `reports lint failure when no report is written`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), ResolvingChecks::class.java)
        val file = root.resolve("app/src/main/kotlin/Probed.kt")

        val reply = withLint { it.lintMain(root, checks, file, NAMING, reported = false) }

        assertThat(reply.outcome.toString()).isEqualTo("UNABLE")
        assertThat(reply.note).matches("lint exit \\d+ without a report")
        assertThat(reply.findings).isEmpty()
    }

    @Test
    fun `omits file and line for cross-file findings and keeps locations for checks that only report`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), GatheringChecks::class.java)
        val file = root.resolve("app/src/main/kotlin/Probed.kt")

        val reply = withLint { it.lintMain(root, checks, file, CALLING) }

        assertThat(told(reply, "Gathers")).containsExactly("0 gathered ProbedBox")
        assertThat(reply.findings.single { it.rule == "Gathers" }.file).isEmpty()
        assertThat(told(reply, "ReadsManifest")).hasSize(1)
        assertThat(told(reply, "ReadsManifest").single()).startsWith("1 ProbedBox has a manifest: ")
        assertThat(told(reply, "ResolvesQualified")).containsExactly("5 probedSize() resolves to a method: true")
        assertThat(reply.outcome.toString()).isEqualTo("TOLD")
    }

    @Test
    fun `explains why lint is inconclusive when a check reads a potentially stale merged manifest`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), GatheringChecks::class.java)
        val file = root.resolve("app/src/main/kotlin/Probed.kt")

        val unsure = "app/AndroidManifest.xml has changed since a build merged it"

        val reply = withLint { it.lintMain(root, checks, file, CALLING, manifestUnsure = unsure) }

        assertThat(reply.outcome.toString()).isEqualTo("UNSURE")
        assertThat(reply.note).isEqualTo("a check reads the merged manifest, and $unsure")
        assertThat(told(reply, "ReadsManifest")).hasSize(1)
    }

    @Test
    fun `reads a Kotlin build script from disk in an environment no later run reuses`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), ResolvingChecks::class.java)
        val script = root.resolve("app/build.gradle.kts")

        val (reply, kept) = withLint { half -> half.lintMain(root, checks, script, "plugins {\n}\n") to half.count() }

        assertThat(reply.outcome.toString()).isEqualTo("TOLD")
        assertThat(reply.findings.filter { it.rule == "LintError" }).isEmpty()
        assertThat(reply.reused).isFalse()
        assertThat(kept).isEqualTo(0)
    }
}
