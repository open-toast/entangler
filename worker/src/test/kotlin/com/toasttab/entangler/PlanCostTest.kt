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
import com.toasttab.entangler.analyzer.detekt.DETEKT_LISTED
import com.toasttab.entangler.analyzer.detekt.TASK_SOURCES
import com.toasttab.entangler.analyzer.lint.LINT_LISTED
import com.toasttab.entangler.analyzer.lint.LINT_MANIFESTS
import com.toasttab.entangler.engine.REREAD
import com.toasttab.entangler.engine.WALKED
import com.toasttab.entangler.workspace.GIT_STARTED
import com.toasttab.entangler.workspace.LISTED
import com.toasttab.entangler.workspace.LOOKED
import com.toasttab.entangler.workspace.Worktree
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.Executor
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val JARS = 150
private const val MODULES = 150
private const val FILES = 24
private const val WRITTEN_SINCE = 3
private val COUNTED = listOf(WALKED, SOURCES, TASK_SOURCES, LOOKED, LISTED, REREAD)
private val HOUR: Duration = Duration.ofHours(1)

private const val LOOK_GITS = 2

private const val RATCHET_GITS = 5

private class Planned(
    val counts: List<Int>,
    val fingerprints: List<String>
)

private fun ended(
    build: WideBuild,
    analyzers: List<Analyzer>,
    worktree: Worktree = build.synced.worktree,
    more: String = "",
    counted: List<String> = COUNTED,
): Planned =
    SPANS.open().use { span ->
        val plans =
            span.during {
                build.sources.flatMapIndexed { index, source ->
                    val contents = listOf(build.content(index + 1, more), build.content(index + 1, "$more\nfun added$index() = 2\n"))
                    contents.flatMap { content -> analyzers.map { it.plan(build.target(source, content, worktree)) } }
                }
            }
        Planned(counted.map(span::counted), plans.map { (it as Plan.Run).fingerprint })
    }

private fun keptUp(build: WideBuild, analyzers: List<Analyzer>): List<Int> =
    SPANS.open().use { span ->
        val looked = build.looks.get()
        span.during {
            build.sources.forEachIndexed { index, source ->
                build.wirings.need(build.synced.worktree, source)
                val contents = listOf(build.content(index + 1), build.content(index + 1, "\nfun added$index() = 2\n"))
                contents.forEach { content -> analyzers.forEach { it.plan(build.target(source, content)) } }
            }
        }
        listOf(span.counted(GIT_STARTED), build.looks.get() - looked)
    }

private fun wide(directory: Path, refresher: Executor = Executor(Runnable::run)): WideBuild =
    WideBuild(directory, JARS, MODULES, FILES, classpaths = HOUR, refresher = refresher).also { build ->
        build.detektTools.reply = { told() }
        build.lintTools.reply = { told() }
    }

class PlanCostTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `turn end scans source dirs once on a large classpath and skips reads and resolution if unchanged`() {
        val build = wide(temporary)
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
        val build = wide(temporary)

        val first = ended(build, listOf(build.lint))
        val second = ended(build, listOf(build.lint))

        assertThat(first.counts).containsExactly(0, 0, 0, 1, MODULES + 1, 0).inOrder()
        assertThat(second.counts).containsExactly(0, 0, 0, 0, 0, 0).inOrder()
        assertThat(second.fingerprints).isEqualTo(first.fingerprints)
        assertThat(build.lintTools.requests).isEmpty()
    }

    @Test
    fun `turn end lint shares one file read, directory scan and manifest and skips reads if unchanged`() {
        val build = wide(temporary)
        val naming = "\nfun naming(api: Api1) = file1(api)\n"
        val counted = listOf(SOURCES, LINT_LISTED, LINT_MANIFESTS)

        val first = ended(build, listOf(build.lint), more = naming, counted = counted)
        val second = ended(build, listOf(build.lint), more = naming, counted = counted)

        assertThat(first.counts).containsExactly(1, 2, 1).inOrder()
        assertThat(second.counts).containsExactly(0, 2, 1).inOrder()
        assertThat(second.fingerprints).isEqualTo(first.fingerprints)
        assertThat(build.lintTools.requests).isEmpty()
    }

    @Test
    fun `at turn end detekt lists each directory once when resolving references from one package`() {
        val build = wide(temporary)

        val first = ended(build, listOf(build.detekt), counted = listOf(DETEKT_LISTED))
        val second = ended(build, listOf(build.detekt), counted = listOf(DETEKT_LISTED))

        assertThat(first.counts + second.counts).containsExactly(2, 2).inOrder()
        assertThat(second.fingerprints).isEqualTo(first.fingerprints)
    }

    @Test
    fun `turn end checks partially watched build logic once and runs git once per query across files`() {
        val build = wide(temporary)
        build.detektBuild.differing = null
        build.wirings.of(build.synced.worktree)

        val detekt = keptUp(build, listOf(build.detekt))
        val lint = keptUp(build, listOf(build.lint))
        val spotless = keptUp(build, listOf(build.spotless))

        assertThat(listOf(detekt, lint, spotless))
            .containsExactly(
                listOf(LOOK_GITS + 1, 1),
                listOf(LOOK_GITS, 1),
                listOf(LOOK_GITS + RATCHET_GITS, 1),
            )
            .inOrder()
    }

    @Test
    fun `first turn end reuses classpaths and class directory scans from sync across both analyzers`() {
        val resolving = SPANS.open()
        val build = wide(temporary) { task -> resolving.during(task::run) }
        val analyzers = listOf(build.detekt, build.lint)
        val before = ended(build, analyzers)
        build.wirings.sync(build.synced.worktree)

        val after = ended(build, analyzers)

        assertThat(listOf(LOOKED, LISTED).map(resolving::counted)).containsExactly(2, MODULES + 1).inOrder()
        assertThat(after.counts).containsExactly(MODULES + 1, 0, 1, 0, 0, 0).inOrder()
        assertThat(after.fingerprints).isEqualTo(before.fingerprints)
    }

    @Test
    fun `turn end reuses classpaths refreshed by a sync in another worktree sharing the stored model`() {
        val resolving = SPANS.open()
        val build = wide(temporary) { task -> resolving.during(task::run) }
        val analyzers = listOf(build.detekt, build.lint)
        val linked = linkedTo(temporary.resolve("linked"), build.root)
        val before = ended(build, analyzers, linked)
        build.wirings.sync(build.synced.worktree)
        val resolved = listOf(LOOKED, LISTED).map(resolving::counted)

        val after = ended(build, analyzers, linked)

        assertThat(listOf(LOOKED, LISTED).map { before.counts[COUNTED.indexOf(it)] }).isEqualTo(resolved)
        assertThat(resolved.first()).isEqualTo(2)
        assertThat(listOf(LOOKED, LISTED).map { after.counts[COUNTED.indexOf(it)] }).containsExactly(0, 0).inOrder()
        assertThat(after.fingerprints).isEqualTo(before.fingerprints)
    }

    @Test
    fun `turn end reuses classpaths refreshed on the next worktree scan after restoring synced build logic`() {
        val resolving = SPANS.open()
        val build = wide(temporary) { task -> resolving.during(task::run) }
        val analyzers = listOf(build.detekt, build.lint)
        val worktree = build.synced.worktree
        val script = build.root.resolve("build.gradle")
        val first = script.readText()
        script.writeText("// another root\n")
        build.wirings.sync(worktree)
        val before = ended(build, analyzers)
        val synced = resolving.counted(LOOKED)
        script.writeText(first)

        build.wirings.need(worktree, build.sources.first())
        val resolved = resolving.counted(LOOKED) - synced
        val after = ended(build, analyzers)

        assertThat(resolved).isEqualTo(2)
        assertThat(listOf(LOOKED, LISTED).map { after.counts[COUNTED.indexOf(it)] }).containsExactly(0, 0).inOrder()
        assertThat(after.fingerprints).isEqualTo(before.fingerprints)
        assertThat(build.synced.runs(build.root)).isEqualTo(2)
    }
}
