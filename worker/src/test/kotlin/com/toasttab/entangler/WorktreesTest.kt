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
import com.toasttab.entangler.workspace.Worktrees
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

internal val USER_HOME: Path = Path.of(System.getProperty("user.home"))

class WorktreesTest(
    @TempDir temporary: Path
) {
    private val base: Path = temporary.resolve("worktrees").createDirectories().toRealPath()
    private val main = base.resolve("repo")
    private val linked = base.resolve("pool/slot-1")
    private val worktrees = Worktrees(SPANS, Unwatched, USER_HOME)

    init {
        main.resolve(".git/worktrees/slot-1").createDirectories()
        linked.createDirectories()
        main.resolve(".git/worktrees/slot-1/gitdir").writeText("$linked/.git\n")
        linked.resolve(".git").writeText("gitdir: $main/.git/worktrees/slot-1\n")
        listOf(main, linked).forEach { it.resolve("gradlew").writeText("") }
    }

    private fun named(command: String): List<Path> =
        concerned(command, null)

    private fun concerned(command: String, directory: Path?): List<Path> =
        worktrees.concerned(command, directory).map { it.root }

    private fun ranIn(command: String, directory: Path): Path? =
        worktrees.ranIn(command, directory)?.root

    @Test
    fun `assigns a file to its nearest enclosing checkout`() {
        val (worktree, relPath) = worktrees.find(main.resolve("app/src/A.kt"))!!

        assertThat(worktree.root).isEqualTo(main)
        assertThat(relPath).isEqualTo("app/src/A.kt")
    }

    @Test
    fun `maps a linked worktree to the main checkout's repository`() {
        val worktree = worktrees.at(linked.resolve("app"))!!

        assertThat(worktree.root).isEqualTo(linked)
        assertThat(worktree.repo.main).isEqualTo(main)
        assertThat(worktree.buildRoots()).containsExactly(linked, main).inOrder()
    }

    @Test
    fun `maps a worktree created by git to the main checkout's repository`() {
        val repository = base.resolve("made").createDirectories()
        git(repository, listOf("init", "--quiet"))
        repository.resolve("gradlew").writeText("")
        git(repository, listOf("add", "."))
        git(repository, listOf("commit", "--quiet", "-m", "first"))
        val added = base.resolve("added")
        git(repository, listOf("worktree", "add", "--quiet", "-b", "here", added.toString()))

        val worktree = worktrees.at(added.resolve("app"))!!

        assertThat(worktree.root).isEqualTo(added)
        assertThat(worktree.repo.main).isEqualTo(repository)
        assertThat(worktree.repo.checkouts()).containsExactly(repository, added)
    }

    @Test
    fun `reloads the worktree list when git's worktree metadata changes`() {
        val watching = FakeWatching()
        val repo = Worktrees(SPANS, watching, USER_HOME).at(main)!!.repo
        val before = repo.checkouts()
        val added = base.resolve("pool/slot-3")
        main.resolve(".git/worktrees/slot-3").createDirectories()
        added.createDirectories()
        main.resolve(".git/worktrees/slot-3/gitdir").writeText("$added/.git\n")
        val untold = repo.checkouts()

        watching.change(main.resolve(".git/worktrees/slot-3"))

        assertThat(before).containsExactly(main, linked)
        assertThat(untold).isSameInstanceAs(before)
        assertThat(repo.checkouts()).containsExactly(main, linked, added)
    }

    @Test
    fun `detects the first linked worktree when git creates its worktree metadata`() {
        val watching = FakeWatching()
        val alone = base.resolve("alone")
        alone.resolve(".git").createDirectories()
        alone.resolve("gradlew").writeText("")
        val repo = Worktrees(SPANS, watching, USER_HOME).at(alone)!!.repo
        val before = repo.checkouts()
        val added = base.resolve("pool/first").createDirectories()
        alone.resolve(".git/worktrees/first").createDirectories()
        alone.resolve(".git/worktrees/first/gitdir").writeText("$added/.git\n")

        watching.change(alone.resolve(".git/worktrees"))

        assertThat(before).containsExactly(alone)
        assertThat(repo.checkouts()).containsExactly(alone, added)
    }

    @Test
    fun `keeps the cached worktree list when git writes unrelated files in its directory`() {
        val watching = FakeWatching()
        val repo = Worktrees(SPANS, watching, USER_HOME).at(main)!!.repo
        val before = repo.checkouts()

        val told = watching.change(main.resolve(".git/index")) + watching.change(main.resolve(".git/worktrees/slot-1/HEAD"))

        assertThat(told).isEqualTo(2)
        assertThat(repo.checkouts()).isSameInstanceAs(before)
    }

    @Test
    fun `matches a linked worktree to its main repo when git uses relative paths`() {
        val relative = base.resolve("pool/slot-2")
        main.resolve(".git/worktrees/slot-2").createDirectories()
        relative.createDirectories()
        main.resolve(".git/worktrees/slot-2/gitdir").writeText("../../../../pool/slot-2/.git\n")
        relative.resolve(".git").writeText("gitdir: ../../repo/.git/worktrees/slot-2\n")
        relative.resolve("gradlew").writeText("")

        val worktree = worktrees.at(relative.resolve("app"))!!

        assertThat(worktree.repo.main).isEqualTo(main)
        assertThat(worktree.repo.checkouts()).containsExactly(main, linked, relative)
    }

    @Test
    fun `resolves a symlinked checkout to its real worktree path`() {
        val link = Files.createSymbolicLink(base.resolve("link"), main)

        val (worktree, relPath) = worktrees.find(link.resolve("app/src/A.kt"))!!

        assertThat(worktree.root).isEqualTo(main)
        assertThat(relPath).isEqualTo("app/src/A.kt")
        assertThat(worktrees.at(link.resolve("app"))).isSameInstanceAs(worktrees.at(main))
        assertThat(worktrees.repos().map { it.main }).containsExactly(main)
    }

    @Test
    fun `matches no checkout for file symlinks or paths through symlinks that leave the checkout`() {
        val outside = base.resolve("outside").createDirectories()
        outside.resolve("Elsewhere.kt").writeText("class Elsewhere\n")
        main.resolve("app/src").createDirectories()
        Files.createSymbolicLink(main.resolve("app/src/Linked.kt"), outside.resolve("Elsewhere.kt"))
        Files.createSymbolicLink(main.resolve("vendor"), outside)
        Files.createSymbolicLink(main.resolve("alias"), main.resolve("app"))

        assertThat(worktrees.find(main.resolve("app/src/Linked.kt"))).isNull()
        assertThat(worktrees.find(main.resolve("vendor/Elsewhere.kt"))).isNull()
        assertThat(worktrees.at(main.resolve("vendor"))).isNull()
        assertThat(worktrees.find(main.resolve("alias/src/A.kt"))!!.second).isEqualTo("app/src/A.kt")
    }

    @Test
    fun `ignores checkouts without a Gradle wrapper`() {
        val plain = base.resolve("plain")
        plain.resolve(".git").createDirectories()

        assertThat(worktrees.find(plain.resolve("src/A.kt"))).isNull()
        assertThat(worktrees.at(plain)).isNull()
    }

    @Test
    fun `ignores files outside checkouts or in build directories`() {
        assertThat(worktrees.find(base.resolve("loose/A.kt"))).isNull()
        assertThat(worktrees.find(main.resolve("app/build/generated/A.kt"))).isNull()
    }

    @Test
    fun `treats a checkout as its own repository unless it's linked`() {
        val nested = main.resolve("vendor/library")
        nested.createDirectories()
        nested.resolve(".git").writeText("gitdir: ../../.git/modules/library\n")
        nested.resolve("gradlew").writeText("")

        val worktree = worktrees.at(nested.resolve("src"))!!

        assertThat(worktree.root).isEqualTo(nested)
        assertThat(worktree.repo.main).isEqualTo(nested)
    }

    @Test
    fun `remembers a repository after looking up a path in it`() {
        assertThat(worktrees.repos()).isEmpty()

        worktrees.find(linked.resolve("app/src/A.kt"))

        assertThat(worktrees.repos().map { it.main }).containsExactly(main)
    }

    @Test
    fun `identifies checkouts from paths in a command`() {
        assertThat(named("cd $linked && python3 fix.py")).containsExactly(linked)
        assertThat(named("diff $main/a.kt '$linked/a.kt'")).containsExactly(main, linked).inOrder()
        assertThat(named("git --git-dir=$main/.git log -1; (cd $linked/app; ls)")).containsExactly(main, linked).inOrder()
    }

    @Test
    fun `ignores longer paths that only share a prefix with a checkout root`() {
        assertThat(named("ls $main-old ${linked}2/src")).isEmpty()
    }

    @Test
    fun `returns no checkouts for a command without checkout paths`() {
        assertThat(named("git status && ./gradlew detekt && cat app/src/A.kt > /dev/null")).isEmpty()
    }

    @Test
    fun `includes named checkouts plus the starting checkout or those the command switches to`() {
        assertThat(concerned("python3 fix.py $linked/a.kt", main)).containsExactly(linked, main).inOrder()
        assertThat(concerned("cd $linked && python3 fix.py", main)).containsExactly(linked)
        assertThat(concerned("cat $main/a.kt; cd \$HERE && ls", linked)).containsExactly(main)
    }

    @Test
    fun `uses the cd destination or current directory when a command names no checkout`() {
        assertThat(concerned("git status && ./gradlew detekt", linked.resolve("app"))).containsExactly(linked)
        assertThat(concerned("cd app && ./gradlew detekt", linked)).containsExactly(linked)
        assertThat(concerned("git fetch; cd '../../repo/app' && ./gradlew detekt", linked)).containsExactly(main)
    }

    @Test
    fun `matches no checkout when cd leaves all checkouts`() {
        assertThat(concerned("cd $base/elsewhere && ./gradlew detekt", linked)).isEmpty()
        assertThat(concerned("cd .. && gradle build", linked)).isEmpty()
        assertThat(concerned("cd ~/no-such-checkout-${System.nanoTime()} && ./gradlew detekt", linked)).isEmpty()
    }

    @Test
    fun `matches no checkout when only the shell can resolve the cd destination`() {
        assertThat(concerned("cd \"\$REPO/app\" && ./gradlew detekt", linked)).isEmpty()
        assertThat(concerned("cd \$(git rev-parse --show-toplevel) && ./gradlew detekt", linked)).isEmpty()
        assertThat(concerned("cd `pwd`/app && ./gradlew detekt", linked)).isEmpty()
        assertThat(concerned("cd - && ./gradlew detekt", linked)).isEmpty()
        assertThat(concerned("cd ~ && ./gradlew detekt", linked)).isEmpty()
        assertThat(concerned("cd && ./gradlew detekt", linked)).isEmpty()
        assertThat(concerned("pushd app && ./gradlew detekt", linked)).isEmpty()
    }

    @Test
    fun `identifies the checkout where the entire command runs`() {
        assertThat(ranIn("./gradlew detekt", linked.resolve("app"))).isEqualTo(linked)
        assertThat(ranIn("cd app && ./gradlew detekt\ncd ../lib && ./gradlew lint", linked)).isEqualTo(linked)
        assertThat(ranIn("cp $main/A.kt A.kt && ./gradlew detekt", linked)).isEqualTo(linked)
    }

    @Test
    fun `matches no checkout across checkouts, outside them or when only the shell can resolve the path`() {
        assertThat(ranIn("cd $main && ./gradlew detekt; cd $linked && ./gradlew lint", linked)).isNull()
        assertThat(ranIn("cd .. && ./gradlew detekt", linked)).isNull()
        assertThat(ranIn("cd \"\$DIR\" && ./gradlew detekt | tee $linked/out.log", linked)).isNull()
        assertThat(ranIn("./gradlew detekt", base)).isNull()
    }

    @Test
    fun `expands ~ and HOME to the supplied home directory in commands`() {
        val inBase = Worktrees(SPANS, Unwatched, base)
        val elsewhere = Worktrees(SPANS, Unwatched, base.resolve("elsewhere"))

        assertThat(inBase.ranIn("cd ~/repo && ./gradlew detekt", linked)?.root).isEqualTo(main)
        assertThat(inBase.ranIn("cd \$HOME/repo && ./gradlew detekt", linked)?.root).isEqualTo(main)
        assertThat(elsewhere.ranIn("cd ~/repo && ./gradlew detekt", linked)).isNull()
    }
}
