package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.workspace.Worktrees
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

class WorktreesTest {
    private val base: Path = Files.createTempDirectory("worktrees").toRealPath()
    private val main = base.resolve("repo")
    private val linked = base.resolve("pool/slot-1")
    private val worktrees = Worktrees(Home(base.resolve("tool")))

    init {
        main.resolve(".git/worktrees/slot-1").createDirectories()
        linked.createDirectories()
        main.resolve(".git/worktrees/slot-1/gitdir").writeText("$linked/.git\n")
        linked.resolve(".git").writeText("gitdir: $main/.git/worktrees/slot-1\n")
        base.resolve("tool/var").createDirectories()
        base.resolve("tool/var/repos.json").writeText("""[{"root":"$main"}]""")
    }

    private fun named(command: String): List<Path> =
        worktrees.named(command).map { it.root }

    @Test
    fun `matches checkouts whose roots appear in the command`() {
        assertThat(named("cd $linked && python3 fix.py")).containsExactly(linked)
        assertThat(named("diff $main/a.kt '$linked/a.kt'")).containsExactly(main, linked).inOrder()
    }

    @Test
    fun `ignores longer paths that only share a prefix with a checkout root`() {
        assertThat(named("ls $main-old ${linked}2/src")).isEmpty()
    }

    @Test
    fun `matches no checkouts when the command mentions no root`() {
        assertThat(named("git status && ./gradlew detekt")).isEmpty()
    }
}
