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

package com.toasttab.entangler.regression

import com.github.ajalt.clikt.core.PrintMessage
import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.client.Installation
import com.toasttab.entangler.client.orFail
import com.toasttab.entangler.client.run
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

private fun git(directory: Path, vararg words: String) {
    val command = listOf("git", "-C", directory.toString()) + IDENTITY + words
    run(command).orFail(command)
}

private val IDENTITY = listOf("-c", "user.name=test", "-c", "user.email=test@example.com", "-c", "commit.gpgsign=false")

private fun todo(): Todo =
    Todo(
        Site(
            Installation(Path.of("/opt/entangler"), Path.of("/run/entangler/worker.sock"), Path.of("/logs/entangler/events.jsonl"), 47912),
            emptyMap(),
            "/home/dev"
        )
    )

class TodoTest {
    @TempDir
    lateinit var temporary: Path

    private fun worktree(vararg files: Pair<String, String>): Path {
        val main = temporary.toRealPath().resolve("main")
        files.forEach { (name, content) -> main.resolve(name).also { it.parent.createDirectories() }.writeText(content) }
        git(main, "init", "--quiet", "--initial-branch", "main")
        git(main, "add", "--all")
        git(main, "commit", "--quiet", "--no-verify", "--message", "First")
        val worktree = temporary.toRealPath().resolve("work")
        git(main, "worktree", "add", "--quiet", "-b", "work", worktree.toString())
        return worktree
    }

    @Test
    fun `accepts a clean worktree with no scratch file`() {
        todo().refuseChanged(worktree("a.txt" to "1"))
    }

    @Test
    fun `rejects a dirty worktree and shows the changes`() {
        val worktree = worktree("a.txt" to "1")
        worktree.resolve("a.txt").writeText("2")
        worktree.resolve("b.txt").writeText("3")

        val thrown = assertThrows<PrintMessage> { todo().refuseChanged(worktree) }

        assertThat(thrown).hasMessageThat().isEqualTo("$worktree has changes of its own. Use a worktree with none:\nM a.txt\n?? b.txt")
        assertThat(thrown.statusCode).isEqualTo(1)
        assertThat(thrown.printError).isTrue()
    }

    @Test
    fun `limits the changes shown for a rejected worktree to the first 400 characters`() {
        val worktree = worktree("a.txt" to "1")
        (10..99).forEach { worktree.resolve("new-$it.txt").writeText("") }

        val thrown = assertThrows<PrintMessage> { todo().refuseChanged(worktree) }

        assertThat(thrown.message?.substringAfter(":\n")).isEqualTo((10..99).joinToString("\n") { "?? new-$it.txt" }.take(400))
    }

    @Test
    fun `rejects a scratch file even if git ignores it`() {
        val worktree = worktree(".gitignore" to "${Scratch.NAME}.kt\n")
        worktree.resolve(Scratch.RELATIVE).also { it.parent.createDirectories() }.writeText(Scratch.CLEAN)

        val thrown = assertThrows<PrintMessage> { todo().refuseChanged(worktree) }

        assertThat(thrown).hasMessageThat().isEqualTo("app/src/main/kotlin/com/example/todo/EntanglerRegression.kt exists already")
        assertThat(thrown.statusCode).isEqualTo(1)
    }

    @Test
    fun `creates a to-do app repo, gives the second worktree its own branch, then builds and syncs it`() {
        Stage(temporary).use { stage ->
            val prepared = Todo(stage.site).prepare()

            val branch = listOf("git", "-C", prepared.toString(), "branch", "--show-current")
            assertThat(prepared).isEqualTo(stage.worktree.toRealPath())
            assertThat(run(branch).orFail(branch).trim()).isEqualTo("regression")
            assertThat(listOf(stage.main, stage.worktree).map { it.resolve("local.properties").readText() }.distinct())
                .containsExactly("sdk.dir=${stage.sdk}\n")
            assertThat(
                stage.built()
            ).containsExactly("--console=plain -q :app:compileDebugKotlin :app:lintDebug :labels:compileKotlin :rules:jar --rerun")
            assertThat(stage.asked()).containsExactly("sync ${stage.worktree}")
            assertThat(stage.changed()).isEmpty()
        }
    }

    @Test
    fun `reports the end of Gradle output and skips sync if the to-do app build fails`() {
        Stage(temporary, "printf 'o%.0s' $(seq 1 1500)\nprintf 'e%.0s' $(seq 1 1500) >&2\nexit 1").use { stage ->
            val thrown = assertThrows<PrintMessage> { Todo(stage.site).prepare() }

            assertThat(thrown).hasMessageThat().isEqualTo("the to-do app did not build:\n" + "o".repeat(500) + "e".repeat(1500))
            assertThat(thrown.statusCode).isEqualTo(1)
            assertThat(stage.installation.launcher.resolveSibling("entangle.asked").exists()).isFalse()
        }
    }

    @Test
    fun `fails before creating the repo if the Android SDK is missing`() {
        Stage(temporary).use { stage ->
            val nowhere = Site(stage.installation, stage.site.environment + ("ANDROID_HOME" to "$temporary/none"), stage.site.home)

            val thrown = assertThrows<PrintMessage> { Todo(nowhere).prepare() }

            assertThat(thrown).hasMessageThat().isEqualTo("the to-do app is an Android app: set ANDROID_HOME to an Android SDK")
            assertThat(stage.main.exists()).isFalse()
        }
    }
}
