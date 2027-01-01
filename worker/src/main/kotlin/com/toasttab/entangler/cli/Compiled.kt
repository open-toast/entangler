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

import com.toasttab.entangler.analyzer.api.Analyzer
import com.toasttab.entangler.analyzer.api.Host
import com.toasttab.entangler.analyzer.api.ModuleClasspath
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.api.classpath
import com.toasttab.entangler.analyzer.api.compiled
import com.toasttab.entangler.analyzer.api.sourcesOf
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktrees
import java.nio.file.Path
import java.time.Duration

internal class Compiled(
    private val worktrees: Worktrees,
    private val wirings: Wirings,
    private val host: Host,
    private val analyzers: List<Analyzer>,
) {
    fun print(path: Path, lint: Boolean): String {
        if (!path.isAbsolute) {
            return "$path: not an absolute path, and the worker does not know the directory it was typed in\n"
        }
        val (worktree, relPath) = worktrees.find(path) ?: return outside(path)
        wirings.settle(worktree, relPath, WAIT)
        val target = Target(worktree, relPath, "", read = true)
        val owner = host.build.wiring(worktree).owner(relPath)
        val tasks = if (lint) listOf(null) else owner?.compiling(relPath).orEmpty().ifEmpty { listOf(null) }
        owner?.dir?.let { module -> tasks.forEach { host.build.reread(worktree, module, sourcesOf(relPath, module), it) } }
        val against = if (lint) null else analyzers.firstNotNullOfOrNull { it.against(target) }
        val none = { skip: Plan.Skip -> "$relPath\n  none ${skip.reason}\n" }
        val classpath =
            when {
                lint -> host.classpath(target) { return none(it) }
                against != null -> host.compiled(target, against.tasked) { return none(it) }
                else -> host.compiled(target) { return none(it) }
            }
        return "$relPath\n" + (facts(classpath) + listOfNotNull(against?.note?.let { "stands $it" })).joinToString("") { "  $it\n" }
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

private val WAIT = Duration.ofMinutes(5)
