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

import com.toasttab.entangler.analyzer.detekt.detektBaseline
import com.toasttab.entangler.engine.BaselineSlices
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.State
import org.openjdk.jmh.annotations.TearDown
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.writeText
import com.toasttab.entangler.analyzer.lint.lintBaseline as lintIndex

private const val FILES = 4_000
private const val ENTRIES_PER_FILE = 8
private const val LINT_FILES = 6_000
private const val LINT_ENTRIES_PER_FILE = 10

@State(Scope.Benchmark)
class BaselinesBenchmark {
    @Suppress("ForbiddenMethodCall/systemTemp")
    private val directory = Files.createTempDirectory("baselines")
    private val baseline = directory.resolve("baseline.xml").also { it.writeText(detektBaseline()) }
    private val lintBaseline = directory.resolve("lint-baseline.xml").also { it.writeText(lintBaseline()) }
    private val scratch = directory.resolve("scratch")
    private val disk = Disk(Spans(), FRESH, UNUSED, ::monotonic, Instant::now)
    private val written = BaselineSlices(directory.resolve("written"), disk).also { it.slice(baseline, "File0.kt", ::detektBaseline) }
    private var unwritten = BaselineSlices(scratch, disk)
    private var next = 0

    @TearDown
    fun delete() {
        directory.toFile().deleteRecursively()
    }

    @Benchmark
    fun firstSlice(): Path =
        BaselineSlices(scratch, disk).slice(baseline, "File0.kt", ::detektBaseline)

    @Benchmark
    fun firstLintSlice(): Path =
        BaselineSlices(scratch, disk).slice(lintBaseline, lintPath(0).substringAfterLast('/'), ::lintIndex)

    @Benchmark
    fun newSlice(): Path {
        if (next == FILES) {
            unwritten = BaselineSlices(scratch, disk)
            next = 0
        }
        return unwritten.slice(baseline, "File${next++}.kt", ::detektBaseline)
    }

    @Benchmark
    fun sliceWithoutEntries(): Path =
        written.slice(baseline, "Missing${next++}.kt", ::detektBaseline)
}

private fun detektBaseline(): String =
    buildString {
        append("<?xml version=\"1.0\" ?>\n<SmellBaseline>\n  <ManuallySuppressedIssues></ManuallySuppressedIssues>\n  <CurrentIssues>\n")
        repeat(FILES) { file ->
            repeat(ENTRIES_PER_FILE) { entry ->
                append(
                    "    <ID>MagicNumber:File$file.kt:com.example.feature.module$file.File$file\$fun compute(value: Int, other: List&lt;String&gt;): Int\$$entry</ID>\n"
                )
            }
        }
        append("  </CurrentIssues>\n</SmellBaseline>\n")
    }

private fun lintPath(file: Int): String =
    "feature/module$file/src/main/java/com/example/feature/module$file/File$file.kt"

private fun lintBaseline(): String =
    buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<issues format=\"6\" by=\"lint 9.5.1\" type=\"baseline\">\n\n")
        repeat(LINT_FILES) { file ->
            repeat(LINT_ENTRIES_PER_FILE) { entry ->
                append(
                    "    <issue\n        id=\"UnusedResources\"\n        message=\"The resource `R.string.label_${file}_$entry` appears to be unused\"\n"
                )
                append(
                    "        errorLine1=\"    &lt;string name=&quot;label_${file}_$entry&quot;>Label&lt;/string>\"\n        errorLine2=\"            ~~~~~~~~~~~~~~~~\">\n"
                )
                append(
                    "        <location\n            file=\"${lintPath(
                        file
                    )}\"\n            line=\"${entry + 1}\"\n            column=\"13\"/>\n    </issue>\n\n"
                )
            }
        }
        append("</issues>\n")
    }
