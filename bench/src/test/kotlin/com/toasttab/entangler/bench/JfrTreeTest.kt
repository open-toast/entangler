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

package com.toasttab.entangler.bench

import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

private const val THREADS = "analysis-.*"
private const val VISITOR = "com.example.rules.LongMethod\$Visitor.visit"

private fun samples(): Sequence<JfrEvent> =
    events(LISTING.lineSequence(), SAMPLES)

class JfrTreeTest {
    @Test
    fun `shows the class and method without the package`() {
        assertThat(short("com.example.Main.main")).isEqualTo("Main.main")
        assertThat(short("Main.main")).isEqualTo("Main.main")
        assertThat(short("(cut)")).isEqualTo("(cut)")
    }

    @Test
    fun `ranks threads by sample count and shows native sample counts`() {
        assertThat(threadCounts(samples()))
            .containsExactly(
                "      2  analysis-1                         0 in native code",
                "      1  analysis-2                         1 in native code",
                "      1  main                               0 in native code",
            )
            .inOrder()
    }

    @Test
    fun `shows frame shares, collapses chains of single calls and lists self samples last`() {
        assertThat(callTree(samples(), THREADS, 2.0, null, 60, null))
            .containsExactly(
                "samples on analysis-.*: 3 (1 in native code)",
                "100.0%  Thread.run",
                "   66.7%  LintTool.analyze",
                "     33.3%  ApiDetector.visit",
                "     33.3%  FileInputStream.readBytes",
                "   33.3%  DetektTool.analyze ... LongMethod\$Visitor.visit (2 frames)",
                "--- top self frames",
                " 33.3%  com.example.lint.checks.ApiDetector.visit",
                " 33.3%  java.io.FileInputStream.readBytes",
                " 33.3%  $VISITOR",
            )
            .inOrder()
    }

    @Test
    fun `starts at the first matching root frame and skips stacks without a match`() {
        assertThat(callTree(samples(), THREADS, 2.0, "LintTool", 60, null).take(4))
            .containsExactly(
                "samples on analysis-.*: 3 (1 in native code), under LintTool: 2",
                "100.0%  LintTool.analyze",
                "   50.0%  ApiDetector.visit",
                "   50.0%  FileInputStream.readBytes",
            )
            .inOrder()
    }

    @Test
    fun `hides frames below the share cutoff or beyond the depth limit`() {
        assertThat(callTree(samples(), THREADS, 50.0, null, 60, null).subList(1, 4))
            .containsExactly("100.0%  Thread.run", "   66.7%  LintTool.analyze", "--- top self frames")
            .inOrder()
        assertThat(callTree(samples(), THREADS, 2.0, null, 0, null).subList(1, 3))
            .containsExactly("100.0%  Thread.run", "--- top self frames")
            .inOrder()
    }

    @Test
    fun `cuts at the first matching class below the root`() {
        assertThat(callTree(samples(), THREADS, 2.0, "LintTool", 60, "Detector"))
            .containsExactly(
                "samples on analysis-.*: 3 (1 in native code), under LintTool: 2",
                "100.0%  LintTool.analyze",
                "   50.0%  (cut)",
                "   50.0%  FileInputStream.readBytes",
                "--- top self frames",
                " 50.0%  (cut)",
                " 50.0%  java.io.FileInputStream.readBytes",
            )
            .inOrder()
        assertThat(callTree(samples(), THREADS, 2.0, "LintTool", 60, "LintTool")[2]).isEqualTo("   50.0%  ApiDetector.visit")
    }

    @Test
    fun `skips stacks with a matching frame when the cut starts with !`() {
        assertThat(callTree(samples(), THREADS, 2.0, "LintTool", 60, "!Detector"))
            .containsExactly(
                "samples on analysis-.*: 3 (1 in native code), under LintTool: 2",
                "left out 1 of 2 samples with a frame matching Detector",
                "100.0%  LintTool.analyze ... FileInputStream.readBytes (2 frames)",
                "--- top self frames",
                "100.0%  java.io.FileInputStream.readBytes",
            )
            .inOrder()
    }

    @Test
    fun `returns an empty tree for no samples`() {
        assertThat(callTree(samples(), "nothing", 2.0, null, 60, null))
            .containsExactly("samples on nothing: 0 (0 in native code)", "--- top self frames")
            .inOrder()
    }

    @Test
    fun `lists threads for - and uses defaults for empty arguments`() {
        val counts = JfrTree { LISTING.lineSequence() }.test(listOf("-"))
        val tree = JfrTree { LISTING.lineSequence() }.test(listOf(THREADS, "", "LintTool", "", ""))
        val narrow = JfrTree { LISTING.lineSequence() }.test(listOf(THREADS, "60", "", "1", "!Detekt"))

        assertThat(counts.stdout.lines().first()).isEqualTo("      2  analysis-1                         0 in native code")
        assertThat(tree.stdout).isEqualTo(callTree(samples(), THREADS, 2.0, "LintTool", 60, null).joinToString("\n", postfix = "\n"))
        assertThat(narrow.stdout).isEqualTo(callTree(samples(), THREADS, 60.0, null, 1, "!Detekt").joinToString("\n", postfix = "\n"))
        assertThat(JfrTree { emptySequence() }.test(emptyList<String>()).statusCode).isEqualTo(1)
    }
}
