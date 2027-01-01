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
import com.toasttab.entangler.analyzer.api.Analyzer
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.detekt.TASK_SOURCES
import com.toasttab.entangler.engine.REREAD
import com.toasttab.entangler.engine.WALKED
import com.toasttab.entangler.workspace.LISTED
import com.toasttab.entangler.workspace.LOOKED
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.Executor
import kotlin.io.path.writeText

private const val JARS = 150
private const val MODULES = 150
private const val FILES = 24
private const val WRITTEN_SINCE = 3
private val COUNTED = listOf(WALKED, SOURCES, TASK_SOURCES, LOOKED, LISTED, REREAD)
private val HOUR: Duration = Duration.ofHours(1)

private class Planned(
    val counts: List<Int>,
    val fingerprints: List<String>
)

private fun ended(build: WideBuild, analyzers: List<Analyzer>, files: Int = FILES): Planned =
    Span().use { span ->
        val plans =
            span.during {
                build.sources.take(files).flatMapIndexed { index, source ->
                    val contents = listOf(build.content(index + 1), build.content(index + 1, "\nfun added$index() = 2\n"))
                    contents.flatMap { content -> analyzers.map { it.plan(build.target(source, content)) } }
                }
            }
        Planned(COUNTED.map(span::counted), plans.map { (it as Plan.Run).fingerprint })
    }

private fun wide(refresher: Executor = Executor(Runnable::run)): WideBuild =
    WideBuild(JARS, MODULES, FILES, classpaths = HOUR, refresher = refresher).also { build ->
        build.detektTools.reply = { told() }
        build.lintTools.reply = { told() }
    }

class PlanCostTest {
    @Test
    fun `turn end scans source dirs once on a large classpath and skips reads and resolution if unchanged`() {
        val build = wide()
        (1..WRITTEN_SINCE).forEach { build.root.resolve("lib$it/src/main/kotlin/lib$it/Api1.kt").writeText("package lib$it\n\nclass Api1\n") }

        val first = ended(build, listOf(build.detekt))
        val second = ended(build, listOf(build.detekt))

        assertThat(first.counts).containsExactly(MODULES + 1, FILES + WRITTEN_SINCE, 1, 1, MODULES + 1, 0).inOrder()
        assertThat(second.counts).containsExactly(MODULES + 1, 0, 1, 0, 0, 0).inOrder()
        assertThat(second.fingerprints).isEqualTo(first.fingerprints)
        assertThat(build.detektTools.requests).isEmpty()
    }

    @Test
    fun `turn end lint skips reads, walks and classpath resolution on an unchanged large classpath`() {
        val build = wide()

        val first = ended(build, listOf(build.lint))
        val second = ended(build, listOf(build.lint))

        assertThat(first.counts).containsExactly(0, 0, 0, 1, MODULES + 1, 0).inOrder()
        assertThat(second.counts).containsExactly(0, 0, 0, 0, 0, 0).inOrder()
        assertThat(second.fingerprints).isEqualTo(first.fingerprints)
        assertThat(build.lintTools.requests).isEmpty()
    }

    @Test
    fun `first turn end reuses classpaths and class directory scans from sync across both analyzers`() {
        val resolving = Span()
        val build = wide { task -> resolving.during(task::run) }
        val analyzers = listOf(build.detekt, build.lint)
        val before = ended(build, analyzers)
        build.wirings.sync(build.synced.worktree)

        val after = ended(build, analyzers)

        assertThat(listOf(LOOKED, LISTED).map(resolving::counted)).containsExactly(2, MODULES + 1).inOrder()
        assertThat(after.counts).containsExactly(MODULES + 1, 0, 1, 0, 0, 0).inOrder()
        assertThat(after.fingerprints).isEqualTo(before.fingerprints)
    }
}
