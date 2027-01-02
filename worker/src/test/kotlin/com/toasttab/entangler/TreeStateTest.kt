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
import com.toasttab.entangler.harness.await
import com.toasttab.entangler.workspace.Differing
import com.toasttab.entangler.workspace.GIT
import com.toasttab.entangler.workspace.UNREAD_HEAD
import com.toasttab.entangler.workspace.gitDirectory
import com.toasttab.entangler.workspace.operationUnderWay
import com.toasttab.entangler.workspace.output
import com.toasttab.entangler.workspace.readBranchChanges
import com.toasttab.entangler.workspace.readCommitsSince
import com.toasttab.entangler.workspace.readCommitted
import com.toasttab.entangler.workspace.readDiffering
import com.toasttab.entangler.workspace.readHead
import com.toasttab.entangler.workspace.readSurvey
import com.toasttab.entangler.workspace.readTreeState
import com.toasttab.entangler.workspace.rewriting
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.assertTimeoutPreemptively
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val BEGAN = 1_700_000_000L
private val HELD_BOUND = Duration.ofMinutes(1)
private val HELD_LIMIT = Duration.ofMinutes(10)

private fun git(root: Path, vararg args: String) {
    git(root, args.toList())
}

private fun gitAt(root: Path, at: Long, vararg args: String) {
    gitAt(root, at, args.toList())
}

private fun repository(directory: Path, at: Long? = null): Path {
    val root = directory.createDirectories()
    git(root, "init", "--quiet")
    root.resolve("src").createDirectories()
    root.resolve("src/Kept.kt").writeText("class Kept\n")
    root.resolve("src/Gone.kt").writeText("class Gone\n")
    root.resolve("src/Old Name.kt").writeText("class Renamed\n")
    root.resolve(".gitignore").writeText("build/\n")
    git(root, "add", ".")
    if (at == null) {
        git(root, "commit", "--quiet", "-m", "first")
    } else {
        gitAt(root, at, "commit", "--quiet", "-m", "first")
    }
    return root
}

class TreeStateTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `lists no changes for an unchanged tree`() {
        assertThat(readTreeState(repository(temporary))!!.present).isEmpty()
    }

    @Test
    fun `lists changed, new and renamed files that still exist`() {
        val root = repository(temporary)
        root.resolve("src/Kept.kt").writeText("class Kept { }\n")
        root.resolve("src/New File.kt").writeText("class New\n")
        root.resolve("src/Gone.kt").deleteExisting()
        git(root, "mv", "src/Old Name.kt", "src/New Name.kt")
        assertThat(readTreeState(root)!!.present.toSet()).containsExactly("src/Kept.kt", "src/New File.kt", "src/New Name.kt")
    }

    @Test
    fun `lists files in a new directory except ignored files`() {
        val root = repository(temporary)
        root.resolve("new module/src/deep").createDirectories()
        root.resolve("new module/build").createDirectories()
        root.resolve("new module/src/First.kt").writeText("class First\n")
        root.resolve("new module/src/deep/Second.kt").writeText("class Second\n")
        root.resolve("new module/build/Generated.kt").writeText("class Generated\n")
        assertThat(readTreeState(root)!!.present.toSet()).containsExactly("new module/src/First.kt", "new module/src/deep/Second.kt")
    }

    @Test
    fun `flags a truncated list of new files`() {
        val root = repository(temporary.resolve("root"))
        val added = root.resolve("added").createDirectories()
        repeat(5_001) { added.resolve("$it.txt").writeText("") }

        val state = readTreeState(root)!!

        assertThat(state.present).hasSize(5_000)
        assertThat(state.whole).isFalse()
        assertThat(readTreeState(repository(temporary.resolve("unchanged")))!!.whole).isTrue()
    }

    @Test
    fun `reads several files as they were at the commit`() {
        val root = repository(temporary)
        root.resolve("src/Kept.kt").writeText("class Changed\n")
        val committed = readCommitted(root, "HEAD", listOf("src/Missing.kt", "src/Kept.kt", "src", "src/Old Name.kt", "src/Also Missing.kt"))
        assertThat(committed).containsExactlyEntriesIn(mapOf("src/Kept.kt" to "class Kept\n", "src/Old Name.kt" to "class Renamed\n"))
    }

    @Test
    fun `treats committed content as unknown when git can't report it`() {
        assertThat(readCommitted(temporary.resolve("not-a-repository").createDirectories(), "HEAD", listOf("src/Kept.kt"))).isNull()
    }

    @Test
    fun `distinguishes an unreadable file in a commit from a missing file`() {
        val root = repository(temporary)
        corrupt(root, "class Kept\n")

        assertThat(readCommitted(root, "HEAD", listOf("src/Kept.kt", "src/Missing.kt"))).isNull()
    }

    @Test
    fun `processes committed files in batches and advances only after the last batch`() {
        val root = repository(temporary)
        val start = readHead(root)!!
        val entered = FileTime.from(Instant.now())
        repeat(45) { root.resolve("src/Many$it.kt").writeText("class Many$it\n") }
        git(root, "add", ".")
        git(root, "commit", "--quiet", "-m", "many")

        val first = readSurvey(root, start, entered, null, emptyMap())!!
        val second = readSurvey(root, first.commit, entered, null, first.modified)!!

        assertThat(first.changed).hasSize(40)
        assertThat(first.commit).isEqualTo(start)
        assertThat(second.changed).hasSize(5)
        assertThat(second.changed.keys).containsNoneIn(first.changed.keys)
        assertThat(second.commit).isEqualTo(readHead(root))
    }

    @Test
    fun `an initially dirty file counts as changed if its timestamp moves forward or backward`() {
        val root = repository(temporary)
        val kept = root.resolve("src/Kept.kt")
        kept.writeText("class Changed\n")
        root.resolve("src/New.kt").writeText("class New\n")
        val differed = readDiffering(root)!!
        val entered = FileTime.from(Instant.now())

        val untouched = readSurvey(root, null, entered, differed, emptyMap())!!
        Files.setLastModifiedTime(kept, FileTime.from(Instant.parse("2020-01-01T00:00:00Z")))
        val touched = readSurvey(root, null, entered, differed, emptyMap())!!

        assertThat(differed.stamps.keys).containsExactly("src/Kept.kt", "src/New.kt")
        assertThat(differed.contents).containsExactly("src/Kept.kt", "class Changed\n", "src/New.kt", "class New\n")
        assertThat(differed.whole).isTrue()
        assertThat(untouched.changed).isEmpty()
        assertThat(touched.changed).containsExactly("src/Kept.kt", "class Changed\n")
        assertThat(touched.unknown).isEmpty()
    }

    @Test
    fun `tracks command edits to Android manifests like source edits and ignores other non-source files`() {
        val root = repository(temporary)
        val differed = readDiffering(root)!!
        val entered = FileTime.from(Instant.now())
        root.resolve("src/main").createDirectories()
        root.resolve("src/main/AndroidManifest.xml").writeText("<manifest/>\n")
        root.resolve("src/main/notes.xml").writeText("<notes/>\n")

        val looked = readSurvey(root, null, entered, differed, emptyMap())!!
        val found = readDiffering(root)!!

        assertThat(looked.changed.keys).containsExactly("src/main/AndroidManifest.xml")
        assertThat(found.stamps.keys).containsExactly("src/main/AndroidManifest.xml")
    }

    @Test
    fun `an initially clean file counts as changed regardless of its timestamp`() {
        val root = repository(temporary)
        val differed = readDiffering(root)!!
        val entered = FileTime.from(Instant.now())
        val copied = root.resolve("src/Copied.kt")
        copied.writeText("class Copied\n")
        Files.setLastModifiedTime(copied, FileTime.from(Instant.parse("2020-01-01T00:00:00Z")))

        val known = readSurvey(root, null, entered, differed, emptyMap())!!
        val partly = readSurvey(root, null, entered, Differing(differed.stamps, whole = false, differed.contents), emptyMap())!!
        val unknown = readSurvey(root, null, entered, null, emptyMap())!!
        val seen = readSurvey(root, null, entered, differed, known.modified)!!

        assertThat(known.changed).containsExactly("src/Copied.kt", null)
        assertThat(partly.changed).isEmpty()
        assertThat(unknown.changed).isEmpty()
        assertThat(seen.changed).isEmpty()
    }

    @Test
    fun `the original content is unknown if the initial git status was unknown or the content was not saved`() {
        val root = repository(temporary)
        val entered = FileTime.from(Instant.now().minusSeconds(60))
        root.resolve("src/Kept.kt").writeText("class Changed\n")
        root.resolve("src/New.kt").writeText("class New\n")
        val unkept = Differing(mapOf("src/Kept.kt" to FileTime.from(Instant.EPOCH)), whole = true, emptyMap())

        val unrecorded = readSurvey(root, null, entered, null, emptyMap())!!
        val partly = readSurvey(root, null, entered, Differing(emptyMap(), whole = false, emptyMap()), emptyMap())!!
        val dropped = readSurvey(root, null, entered, unkept, emptyMap())!!

        assertThat(unrecorded.unknown).containsExactly("src/Kept.kt", "src/New.kt")
        assertThat(unrecorded.changed).containsExactly("src/Kept.kt", null, "src/New.kt", null)
        assertThat(partly.unknown).containsExactly("src/New.kt")
        assertThat(partly.changed).containsExactly("src/Kept.kt", "class Kept\n", "src/New.kt", null)
        assertThat(dropped.unknown).containsExactly("src/Kept.kt")
        assertThat(dropped.changed).containsExactly("src/Kept.kt", null, "src/New.kt", null)
    }

    @Test
    fun `changes are unknown when git cannot read the directory`() {
        assertThat(readDiffering(temporary.resolve("not-a-repository").createDirectories())).isNull()
    }

    @Test
    fun `kills the command and its child processes on timeout`() {
        val pid = temporary.resolve("started").createDirectories().resolve("pid")

        val printed = output(listOf("sh", "-c", "sleep 60 & echo ${'$'}! > '$pid'; wait"), emptyMap(), null, Duration.ofSeconds(2))

        assertThat(printed).isNull()
        await { ProcessHandle.of(pid.readText().trim().toLong()).map { !it.isAlive }.orElse(true) }
    }

    @Test
    fun `times out a command that keeps running after closing stdout`() {
        val printed = output(listOf("sh", "-c", "echo printed; exec >&-; exec sleep 60"), emptyMap(), null, Duration.ofMillis(500))

        assertThat(printed).isNull()
    }

    @Test
    fun `writes the input to the command's stdin`() {
        val printed = output(listOf("cat"), emptyMap(), "given\n".toByteArray(), Duration.ofMinutes(2))

        assertThat(printed?.decodeToString()).isEqualTo("given\n")
    }

    @Test
    fun `keeps stdout even if the command exits without reading stdin`() {
        val printed = output(listOf("sh", "-c", "echo printed"), emptyMap(), ByteArray(4 * 1024 * 1024), Duration.ofMinutes(2))

        assertThat(printed?.decodeToString()).isEqualTo("printed\n")
    }

    @Test
    fun `returns output at command exit without waiting for the output stream to close`() {
        val held = temporary.resolve("held").createDirectories()
        val release = held.resolve("release")
        val pid = held.resolve("pid")
        val waiting = "while [ ! -e '$release' ] && kill -0 ${'$'}PPID 2>/dev/null; do sleep 0.05; done"
        val command = listOf("sh", "-c", "($waiting & echo ${'$'}! > '$pid'); echo printed")

        val printed =
            try {
                assertTimeoutPreemptively(HELD_BOUND) { output(command, emptyMap(), null, HELD_LIMIT) }
            } finally {
                release.writeText("")
                await { ProcessHandle.of(pid.readText().trim().toLong()).map { !it.isAlive }.orElse(true) }
            }

        assertThat(printed?.decodeToString()).isEqualTo("printed\n")
    }

    @Test
    fun `marks HEAD as unread rather than absent if git times out or fails to start`() {
        val root = repository(temporary.resolve("root"))
        val unborn = temporary.resolve("tree-state-unborn").createDirectories()
        git(unborn, "init", "--quiet")

        val read = UNANSWERING.map { silent -> readHead(root, silentOn("rev-parse", silent)) }

        assertThat(read).containsExactly(UNREAD_HEAD, UNREAD_HEAD)
        assertThat(readHead(unborn)).isNull()
        assertThat(readHead(temporary.resolve("not-a-repository").createDirectories())).isEqualTo(UNREAD_HEAD)
    }

    @Test
    fun `returns unknown changes since a known commit if git cannot read the reflog or a commit's files`() {
        val root = repository(temporary)
        val start = readHead(root)!!
        root.resolve("src/Kept.kt").writeText("class Kept { }\n")
        git(root, "commit", "--quiet", "-am", "second")

        val read = listOf("reflog", "diff-tree").flatMap { command -> UNANSWERING.map { readCommitsSince(root, start, silentOn(command, it)) } }

        assertThat(read).containsExactly(null, null, null, null)
    }

    @Test
    fun `returns no scan result if git cannot list commits whether or not the initial HEAD was known`() {
        val root = repository(temporary)
        val start = readHead(root)!!
        val entered = FileTime.from(Instant.now())
        root.resolve("src/Kept.kt").writeText("class Kept { }\n")
        git(root, "commit", "--quiet", "-am", "second")

        val looks =
            listOf(start, UNREAD_HEAD).flatMap { since ->
                UNANSWERING.map { readSurvey(root, since, entered, null, emptyMap(), silentOn("reflog", it)) }
            }

        assertThat(looks).containsExactly(null, null, null, null)
        assertThat(readSurvey(root, start, entered, null, emptyMap())!!.changed.keys).containsExactly("src/Kept.kt")
    }

    @Test
    fun `finds commits since session start even if git could not read HEAD at the time`() {
        val root = repository(temporary, BEGAN)
        val start = readHead(root)!!
        val entered = FileTime.from(Instant.ofEpochSecond(BEGAN + 10, 500_000_000))
        root.resolve("src/Kept.kt").writeText("class Kept { }\n")
        gitAt(root, BEGAN + 20, "commit", "--quiet", "-am", "second")
        gitAt(root, BEGAN + 30, "checkout", "--quiet", "--detach")
        root.resolve("src/Gone.kt").writeText("class Gone { }\n")
        gitAt(root, BEGAN + 40, "commit", "--quiet", "-am", "third")

        val unread = readSurvey(root, UNREAD_HEAD, entered, null, emptyMap())!!
        val told = readSurvey(root, start, entered, null, emptyMap())!!

        assertThat(unread.changed.keys).containsExactly("src/Kept.kt", "src/Gone.kt").inOrder()
        assertThat(listOf(unread.commit, unread.changed, unread.modified, unread.unknown, unread.lost))
            .containsExactly(told.commit, told.changed, told.modified, told.unknown, false)
            .inOrder()
        assertThat(unread.commit).isEqualTo(readHead(root))
    }

    @Test
    fun `reports lost commits if the reflog lacks the initial HEAD and finds later commits on rescan`() {
        fun looked(directory: Path, entered: Long, vararg commits: Long): List<Any?> {
            val root = repository(directory, BEGAN)
            commits.forEachIndexed { index, at ->
                root.resolve("src/Kept.kt").writeText("class Kept { val at = $index }\n")
                gitAt(root, at, "commit", "--quiet", "-am", "next")
            }
            val first = readSurvey(root, UNREAD_HEAD, FileTime.from(Instant.ofEpochSecond(entered)), null, emptyMap())!!
            root.resolve("src/Gone.kt").writeText("class Gone { }\n")
            gitAt(root, BEGAN + 90, "commit", "--quiet", "-am", "later")
            val second = readSurvey(root, first.commit, FileTime.from(Instant.ofEpochSecond(entered)), null, emptyMap())!!
            return listOf(first.lost, first.changed.keys, first.commit == second.commit, second.lost, second.changed.keys)
        }

        val before = looked(temporary.resolve("before"), BEGAN - 5, BEGAN + 20)
        val near = listOf(BEGAN + 19, BEGAN + 20, BEGAN + 21).map { looked(temporary.resolve("near$it"), it, BEGAN + 20) }
        val disordered = looked(temporary.resolve("disordered"), BEGAN + 10, BEGAN + 20, BEGAN + 5)
        val unrecorded =
            repository(temporary.resolve("unrecorded"), BEGAN).also { gitAt(it, BEGAN + 50, "reflog", "expire", "--expire=all", "--all") }
        val none = readSurvey(unrecorded, UNREAD_HEAD, FileTime.from(Instant.ofEpochSecond(BEGAN + 10)), null, emptyMap())!!

        (near + listOf(before, disordered)).forEach {
            assertThat(it).containsExactly(true, emptySet<String>(), false, false, setOf("src/Gone.kt")).inOrder()
        }
        assertThat(listOf(none.lost, none.commit)).containsExactly(true, readHead(unrecorded)).inOrder()
    }

    @Test
    fun `keeps an unread HEAD marked unread when the checkout still has no commits`() {
        val unborn = temporary.resolve("tree-state-unborn").createDirectories()
        git(unborn, "init", "--quiet")

        val look = readSurvey(unborn, UNREAD_HEAD, FileTime.from(Instant.now()), null, emptyMap())!!

        assertThat(listOf(look.commit, look.lost)).containsExactly(null, false).inOrder()
    }

    @Test
    fun `returns unknown contents if git cannot verify which files are missing from the commit`() {
        val root = repository(temporary)

        val read = UNANSWERING.map { readCommitted(root, "HEAD", listOf("src/Kept.kt", "src/Missing.kt"), silentOn("ls-tree", it)) }

        assertThat(read).containsExactly(null, null)
        assertThat(readCommitted(root, "HEAD", listOf("src/Kept.kt", "src/Missing.kt"))!!.keys).containsExactly("src/Kept.kt")
    }

    @Test
    fun `lists commits since a known commit oldest first with their changed files`() {
        val root = repository(temporary)
        val start = readHead(root)!!
        root.resolve("src/Kept.kt").writeText("class Kept { }\n")
        git(root, "commit", "--quiet", "-am", "second")
        root.resolve("src/Added.kt").writeText("class Added\n")
        root.resolve("src/Gone.kt").deleteExisting()
        git(root, "add", ".")
        git(root, "commit", "--quiet", "-m", "third")

        val commits = readCommitsSince(root, start, GIT)!!

        assertThat(commits.map { it.files }).containsExactly(listOf("src/Kept.kt"), listOf("src/Added.kt")).inOrder()
        assertThat(commits.last().id).isEqualTo(readHead(root))
        assertThat(readTreeState(root)!!.commit).isEqualTo(readHead(root))
        assertThat(readCommitted(root, "${commits.first().id}^", listOf("src/Kept.kt", "src/Added.kt")))
            .containsExactlyEntriesIn(mapOf("src/Kept.kt" to "class Kept\n"))
    }

    @Test
    fun `returns no commits if the starting commit is missing from the reflog`() {
        val root = repository(temporary)
        root.resolve("src/Kept.kt").writeText("class Kept { }\n")
        git(root, "commit", "--quiet", "-am", "second")

        assertThat(readCommitsSince(root, "0".repeat(40), GIT)).isEmpty()
    }

    @Test
    fun `finds a local commit no matter how often HEAD has moved since`() {
        val root = repository(temporary)
        val start = readHead(root)!!
        root.resolve("src/Kept.kt").writeText("class Changed\n")
        git(root, "commit", "--quiet", "-am", "second")
        repeat(45) { git(root, "commit", "--quiet", "--allow-empty", "-m", "move $it") }

        assertThat(readCommitsSince(root, start, GIT)!!.flatMap { it.files }).containsExactly("src/Kept.kt")
    }

    @Test
    fun `switching branches does not count as a local commit`() {
        val root = repository(temporary)
        val start = readHead(root)!!
        git(root, "checkout", "--quiet", "-b", "other")
        root.resolve("src/Kept.kt").writeText("class Kept { }\n")
        git(root, "commit", "--quiet", "-am", "on other")
        val other = readHead(root)!!
        git(root, "checkout", "--quiet", "-")
        git(root, "merge", "--quiet", "--ff-only", "other")

        assertThat(readCommitsSince(root, start, GIT)!!.flatMap { it.files }).isEmpty()
        assertThat(readCommitsSince(root, other, GIT)).isEmpty()
    }

    @Test
    fun `detects a conflicted merge until it ends, including in linked worktrees`() {
        val main = repository(temporary.resolve("main"))
        val root = temporary.resolve("linked").createDirectories().resolve("worktree")
        git(main, "worktree", "add", "--quiet", "-b", "here", root.toString())
        git(main, "checkout", "--quiet", "-b", "other")
        main.resolve("src/Kept.kt").writeText("class Kept { val other = 1 }\n")
        git(main, "commit", "--quiet", "-am", "on other")
        root.resolve("src/Kept.kt").writeText("class Kept { val here = 1 }\n")
        git(root, "commit", "--quiet", "-am", "here")
        assertThat(operationUnderWay(root)).isFalse()

        assertThrows<IllegalStateException> { git(root, "merge", "--quiet", "other") }

        assertThat(operationUnderWay(root)).isTrue()
        assertThat(operationUnderWay(main)).isFalse()
        git(root, "merge", "--abort")
        assertThat(operationUnderWay(root)).isFalse()
    }

    @Test
    fun `detects git rewrites by the index lock even in linked worktrees`() {
        val main = repository(temporary.resolve("main"))
        val root = temporary.resolve("linked").createDirectories().resolve("worktree")
        git(main, "worktree", "add", "--quiet", "-b", "here", root.toString())
        val lock = main.resolve(".git/worktrees/worktree/index.lock")
        assertThat(rewriting(root)).isFalse()

        lock.writeText("")

        assertThat(rewriting(root)).isTrue()
        assertThat(rewriting(main)).isFalse()
        lock.deleteExisting()
        assertThat(rewriting(root)).isFalse()
        main.resolve(".git/index.lock").writeText("")
        assertThat(rewriting(main)).isTrue()
    }

    @Test
    fun `includes committed and uncommitted changes since branching off the default branch`() {
        val origin = repository(temporary.resolve("origin"))
        val root = temporary.resolve("clone").createDirectories()
        git(root, "clone", "--quiet", origin.toString(), ".")
        git(root, "checkout", "--quiet", "-b", "feature")
        root.resolve("src/Kept.kt").writeText("class Kept { }\n")
        git(root, "commit", "--quiet", "-am", "on feature")
        root.resolve("src/New.kt").writeText("class New\n")

        val changes = readBranchChanges(root, readTreeState(root)!!)!!

        assertThat(changes.files.toSet()).containsExactly("src/Kept.kt", "src/New.kt")
        assertThat(readCommitted(root, changes.base, changes.files)).containsExactlyEntriesIn(mapOf("src/Kept.kt" to "class Kept\n"))
    }

    @Test
    fun `returns no branch changes when origin has no default branch`() {
        val root = repository(temporary)

        assertThat(readBranchChanges(root, readTreeState(root)!!)).isNull()
    }

    @Test
    fun `a directory outside a repository has no tree state`() {
        assertThat(readTreeState(temporary.resolve("not-a-repository").createDirectories())).isNull()
    }

    @Test
    fun `finds the git directory directly or via a linked worktree file and returns none if both are absent`() {
        val base = temporary.resolve("git-directory").createDirectories().toRealPath()
        val main = base.resolve("main").also { it.resolve(".git").createDirectories() }
        val linked = base.resolve("linked").createDirectories().also { it.resolve(".git").writeText("gitdir: ../main/.git/worktrees/linked\n") }
        val bare = base.resolve("bare").createDirectories()
        val unnamed = base.resolve("unnamed").createDirectories().also { it.resolve(".git").writeText("no directory named\n") }

        assertThat(gitDirectory(main)).isEqualTo(main.resolve(".git"))
        assertThat(gitDirectory(linked)).isEqualTo(main.resolve(".git/worktrees/linked"))
        assertThat(gitDirectory(bare)).isNull()
        assertThat(gitDirectory(unnamed)).isNull()
    }
}
