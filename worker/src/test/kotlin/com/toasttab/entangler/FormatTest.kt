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
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.Formatting
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.api.UNFORMATTED
import com.toasttab.entangler.cli.Format
import com.toasttab.entangler.workspace.GradleProcess
import com.toasttab.entangler.workspace.SyncRunner
import com.toasttab.entangler.workspace.Worktrees
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val UNTIDY = "class A  \n"
private const val TIDY = "class A\n"
private const val NONE = "entangler: format passed: 0 files, 0 rewritten, 0 with problems left, 0 not formatted\n"
private const val UNABLE = "entangler: format incomplete: 1 file, 0 rewritten, 0 with problems left, 1 not formatted\n"

private fun passed(rewritten: Int): String =
    "entangler: format passed: 1 file, $rewritten rewritten, 0 with problems left, 0 not formatted\n"

class FormatTest(
    @TempDir temporary: Path
) {
    private val synced = SyncedRepository(temporary)
    private val file = synced.main.resolve("app/src/A.kt").also { it.parent.createDirectories() }
    private val seen = mutableListOf<Target>()

    private fun format(formatter: (Target) -> Formatting): Format =
        Format(
            Worktrees(SPANS, Unwatched, USER_HOME),
            synced.wirings(),
            listOf({ Formatting.NotCovered }, { target -> formatter(target.also(seen::add)) })
        )

    private fun rewrite(formatter: (Target) -> Formatting): String =
        format(formatter).rewrite(listOf(file))

    private fun tidying(target: Target): Formatting =
        if (target.relPath.endsWith(".kt") || target.relPath.endsWith(".sh")) {
            Formatting.Done(target.content.replace("  \n", "\n"), emptyList())
        } else {
            Formatting.NotCovered
        }

    private fun branchFromHere() {
        synced.git("update-ref", "refs/remotes/origin/main", "HEAD")
        synced.git("symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/main")
    }

    @Test
    fun `writes the first matching formatter's output when it differs from the file`() {
        file.writeText(UNTIDY)

        assertThat(rewrite { Formatting.Done(TIDY, emptyList()) }).isEqualTo("app/src/A.kt: formatted\n${passed(1)}")

        assertThat(file.readText()).isEqualTo(TIDY)
        assertThat(seen.single().relPath).isEqualTo("app/src/A.kt")
        assertThat(seen.single().content).isEqualTo(UNTIDY)
    }

    @Test
    fun `waits for sync and formats the file using the updated build configuration`() {
        file.writeText(UNTIDY)
        val begun = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val held =
            SyncRunner { command, directory, output, limit, stop ->
                begun.countDown()
                gate.await()
                GradleProcess.run(command, directory, output, limit, stop)
            }
        val wirings = synced.wirings(held, Instant::now) {}
        val covering = { target: Target ->
            val unsynced = wirings.outdated(synced.worktree, target.relPath).isNotEmpty()
            if (unsynced) Formatting.NotCovered else Formatting.Done(TIDY, emptyList())
        }
        val format = Format(Worktrees(SPANS, Unwatched, USER_HOME), wirings, listOf(covering))

        val rewriting = CompletableFuture.supplyAsync { format.rewrite(listOf(file)) }
        begun.await()
        gate.countDown()

        assertThat(rewriting.get(2, TimeUnit.MINUTES)).isEqualTo("app/src/A.kt: formatted\n${passed(1)}")
    }

    @Test
    fun `skips writing an already formatted file`() {
        file.writeText(TIDY)
        val written = Files.getLastModifiedTime(file)

        assertThat(rewrite { Formatting.Done(TIDY, emptyList()) }).isEqualTo("app/src/A.kt: already formatted\n${passed(0)}")

        assertThat(Files.getLastModifiedTime(file)).isEqualTo(written)
    }

    @Test
    fun `preserves edits made while formatting a file`() {
        file.writeText(UNTIDY)

        val said =
            rewrite {
                file.writeText("class Other\n")
                Formatting.Done(TIDY, emptyList())
            }

        assertThat(said).isEqualTo(
            "app/src/A.kt: changed while it was being formatted, so it was left as it is. Run the command again.\n$UNABLE"
        )
        assertThat(file.readText()).isEqualTo("class Other\n")
    }

    @Test
    fun `lists unfixable formatting issues with their line numbers`() {
        file.writeText(UNTIDY)
        val wildcard = Finding("spotless", UNFORMATTED, "no wildcard imports", 1, 1)

        assertThat(rewrite { Formatting.Done(TIDY, listOf(wildcard)) })
            .isEqualTo(
                "app/src/A.kt: formatted, but formatting cannot correct:\n  format: no wildcard imports\n    class A\n" +
                    "entangler: format found problems: 1 file, 1 rewritten, 1 with problems left, 0 not formatted\n"
            )
    }

    @Test
    fun `leaves files untouched if no formatter applies, formatting fails or they're outside all checkouts`() {
        file.writeText(UNTIDY)
        val outside = synced.base.resolve("loose/B.kt")

        assertThat(rewrite { Formatting.NotCovered }).isEqualTo("app/src/A.kt: no formatter of the build covers this file\n${passed(0)}")
        assertThat(rewrite { Formatting.Unable("the step is not fetched") }).isEqualTo("app/src/A.kt: the step is not fetched\n$UNABLE")
        assertThat(rewrite { error("broke") }).startsWith("app/src/A.kt: java.lang.IllegalStateException: broke")
        assertThat(rewrite { error("broke") }).endsWith("\n$UNABLE")
        assertThat(Format(Worktrees(SPANS, Unwatched, USER_HOME), synced.wirings(), emptyList()).rewrite(listOf(outside))).isEqualTo(
            "$outside: not in a git checkout with a Gradle wrapper\n" +
                "entangler: format failed: 0 files, 0 rewritten, 0 with problems left, 0 not formatted, 1 path not reached\n"
        )
        assertThat(file.readText()).isEqualTo(UNTIDY)
    }

    @Test
    fun `formats each supported file the branch changed in the directory once even if also named`() {
        branchFromHere()
        file.writeText(UNTIDY)
        val other = synced.main.resolve("app/src/B.kt").also { it.writeText(UNTIDY) }
        val notes = synced.main.resolve("app/notes.txt").also { it.writeText(UNTIDY) }
        val script = synced.main.resolve("app/run.sh").also { it.writeText(UNTIDY) }
        synced.main.resolve("app/large.sh").writeText(UNTIDY + "# filler\n".repeat(120_000))
        synced.git("add", "app/src/A.kt")
        synced.git("commit", "--quiet", "-m", "one")

        val said = format(::tidying).rewrite(listOf(synced.main.resolve("app"), other))

        assertThat(said.lines()).containsExactly(
            "app/src/A.kt: formatted",
            "app/run.sh: formatted",
            "app/src/B.kt: formatted",
            "entangler: format passed: 3 files, 3 rewritten, 0 with problems left, 0 not formatted",
            "",
        )
        assertThat(listOf(file, other, script, notes).map { it.readText() }).containsExactly(TIDY, TIDY, TIDY, UNTIDY).inOrder()
    }

    @Test
    fun `nothing to format if no formatter covers the branch changes in the directory`() {
        branchFromHere()
        val said = "the branch changes no file here that a formatter covers\n$NONE"
        val docs = synced.main.resolve("docs").createDirectories()

        val unchanged = format(::tidying).rewrite(listOf(synced.main))
        docs.resolve("notes.md").writeText(UNTIDY)
        val uncovered = format(::tidying).rewrite(listOf(docs))

        assertThat(unchanged).isEqualTo("${synced.main}: $said")
        assertThat(uncovered).isEqualTo("$docs: $said")
    }

    @Test
    fun `skips unreadable named files and fails the format command`() {
        file.writeText(UNTIDY)
        Files.setPosixFilePermissions(file, emptySet())
        assumeFalse(Files.isReadable(file))

        assertThat(format(::tidying).rewrite(listOf(file))).isEqualTo(
            "$file: unreadable\nentangler: format failed: 0 files, 0 rewritten, 0 with problems left, 0 not formatted, 1 path not reached\n"
        )
    }

    @Test
    fun `rejects relative format paths without resolving them against the worker's working directory`() {
        file.writeText(UNTIDY)
        val relative = Path.of("").toAbsolutePath().relativize(file)

        assertThat(format(::tidying).rewrite(listOf(relative)))
            .isEqualTo(
                "$relative: not an absolute path, and the worker does not know the directory it was typed in\n" +
                    "entangler: format failed: 0 files, 0 rewritten, 0 with problems left, 0 not formatted, 1 path not reached\n"
            )
        assertThat(file.readText()).isEqualTo(UNTIDY)
    }

    @Test
    fun `without a base branch format processes uncommitted changes in the directory and fails`() {
        file.writeText(UNTIDY)
        val said = "${synced.main}: git names no default branch of origin to compare with, so only uncommitted changes were read\n"
        val ending = "entangler: format failed: 1 file, 1 rewritten, 0 with problems left, 0 not formatted, 1 path not reached\n"
        val outside = synced.base

        assertThat(format(::tidying).rewrite(listOf(synced.main))).isEqualTo("${said}app/src/A.kt: formatted\n$ending")
        assertThat(format(::tidying).rewrite(listOf(synced.main.resolve("gradle")))).startsWith("${synced.main.resolve("gradle")}: git names")
        assertThat(format(::tidying).rewrite(listOf(outside))).startsWith("$outside: not in a git checkout with a Gradle wrapper\n")
        assertThat(file.readText()).isEqualTo(TIDY)
    }
}
