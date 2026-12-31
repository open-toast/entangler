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

package com.toasttab.entangler.cli

import com.toasttab.entangler.analyzer.api.Host
import com.toasttab.entangler.analyzer.api.ModuleClasspath
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.api.classpath
import com.toasttab.entangler.analyzer.api.compiled
import com.toasttab.entangler.analyzer.api.sourcesOf
import com.toasttab.entangler.workspace.Worktree
import com.toasttab.entangler.workspace.Worktrees
import java.nio.file.Path

internal class Compiled(
    private val worktrees: Worktrees,
    private val synced: (Worktree, String) -> Unit,
    private val host: Host,
) {
    fun print(path: Path, lint: Boolean): String {
        val (worktree, relPath) = worktrees.find(path) ?: return outside(path)
        synced(worktree, relPath)
        val target = Target(worktree, relPath, "")
        val owner = host.build.wiring(worktree).owner(relPath)
        val task = owner?.compiling(relPath)?.firstOrNull()?.takeIf { !lint }
        owner?.dir?.let { host.build.reread(worktree, it, sourcesOf(relPath, it), task) }
        val none = { skip: Plan.Skip -> "$relPath\n  none ${skip.reason}\n" }
        val classpath = if (lint) host.classpath(target) { return none(it) } else host.compiled(target) { return none(it) }
        return "$relPath\n" + facts(classpath).joinToString("") { "  $it\n" }
    }

    private fun facts(classpath: ModuleClasspath): List<String> =
        listOf(
            "module ${classpath.module}",
            "variant ${classpath.variant}",
            "modeled ${classpath.modeled}",
            "origin ${classpath.origin}"
        ) +
            listOfNotNull(classpath.task?.let { "task $it" }) +
            classpath.boot.map { "boot $it" } +
            classpath.entries.map { "entry $it" } +
            classpath.friends.map { "friend $it" } +
            classpath.sources.map { "source $it" } +
            classpath.unbuilt.map { "unbuilt ${it.named}${it.builder?.let { task -> " ($task)" }.orEmpty()}" }
}
