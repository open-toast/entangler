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

import com.toasttab.entangler.client.GRADLE
import com.toasttab.entangler.client.Installation
import com.toasttab.entangler.client.Worker
import com.toasttab.entangler.client.deleteTree
import com.toasttab.entangler.client.orFail
import com.toasttab.entangler.client.refusal
import com.toasttab.entangler.client.remade
import com.toasttab.entangler.client.run
import com.toasttab.entangler.client.todoRepository
import com.toasttab.entangler.client.todoSdk
import java.nio.file.Path
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.writeText

internal class Site(
    val installation: Installation,
    val environment: Map<String, String>,
    val home: String,
)

internal class Todo(
    private val site: Site
) {
    val fixture: Path = site.installation.home.resolve("regression/todo")
    val checkouts: Path = site.installation.home.resolve("var/regression")
    val main: Path = checkouts.resolve("todo")
    val worktree: Path = checkouts.resolve("todo-work")

    fun prepare(): Path {
        val sdk = todoSdk(site.environment, site.home)
        remade(fixture, checkouts.resolve("fixture.sha256"), main.resolve(".git")) {
            deleteTree(checkouts)
            todoRepository(fixture, main, sdk, ::git)
            git(listOf("worktree", "add", "--quiet", "-b", "regression", worktree.toString()))
        }
        listOf(main, worktree).forEach { it.resolve("local.properties").writeText("sdk.dir=$sdk\n") }
        val built = run(GRADLE + BUILT, worktree, environment = site.environment)
        if (built.status != 0) {
            throw refusal("the to-do app did not build:\n" + (built.output + built.errors).takeLast(BUILD_OUTPUT_KEPT))
        }
        val sync = listOf(site.installation.launcher.toString(), "sync", worktree.toString())
        run(sync, environment = site.environment).orFail(sync)
        return worktree.toRealPath()
    }

    private fun git(words: List<String>) {
        val command = listOf("git", "-C", main.toString(), "-c", "user.name=entangler", "-c", "user.email=entangler@example.com") + words
        run(command, environment = site.environment).orFail(command)
    }

    fun refuseChanged(worktree: Path) {
        val status = listOf("git", "-C", worktree.toString(), "status", "--porcelain")
        val changed = run(status).orFail(status).trim()
        if (changed.isNotEmpty()) {
            throw refusal("$worktree has changes of its own. Use a worktree with none:\n" + changed.take(CHANGES_SHOWN))
        }
        if (worktree.resolve(Scratch.RELATIVE).exists()) {
            throw refusal("${Scratch.RELATIVE} exists already")
        }
    }
}

internal class Prepared(
    val site: Site,
    val worker: Worker,
    val todo: Todo,
    val worktree: Path,
    val checks: Checks,
)

internal fun withTodo(site: Site, telling: Boolean, scratch: List<String>, work: (Prepared) -> Unit): Int {
    val worker = Worker(site.installation)
    val todo = Todo(site)
    val worktree = todo.prepare()
    if (telling) {
        worker.requireTelling()
    } else {
        worker.start()
    }
    todo.refuseChanged(worktree)
    val checks = Checks(::println)
    try {
        work(Prepared(site, worker, todo, worktree, checks))
    } finally {
        scratch.forEach { worktree.resolve(it).deleteIfExists() }
    }
    return checks.finish()
}

private val BUILT = listOf(":app:compileDebugKotlin", ":app:lintDebug", ":labels:compileKotlin", ":rules:jar", "--rerun")
private const val BUILD_OUTPUT_KEPT = 2000
private const val CHANGES_SHOWN = 400
