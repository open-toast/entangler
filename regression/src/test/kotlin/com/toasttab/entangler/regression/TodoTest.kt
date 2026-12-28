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
import kotlin.io.path.writeText

private fun git(directory: Path, vararg words: String) {
    val command = listOf("git", "-C", directory.toString()) + IDENTITY + words
    run(command).orFail(command)
}

private val IDENTITY = listOf("-c", "user.name=test", "-c", "user.email=test@example.com", "-c", "commit.gpgsign=false")

private fun todo(): Todo =
    Todo(Installation(Path.of("/opt/entangler"), Path.of("/run/entangler/worker.sock"), Path.of("/logs/entangler/events.jsonl"), 47912))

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
}
