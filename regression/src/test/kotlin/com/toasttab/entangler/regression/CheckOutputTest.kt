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

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

private const val SCRATCH = "app/src/main/kotlin/com/example/todo/EntanglerRegression.kt"
private const val NEIGHBOR = "app/src/main/kotlin/com/example/todo/TaskFormatter.kt"
private const val LINT_LINE = "  lint       OK        81.3 ms   "
private const val DETEKT_LINE = "  detekt     OK        cached    "
private val OUTPUT =
    """
    $SCRATCH
    $LINT_LINE
        4:38 NewApi: Call requires API level 26 (current min is 24): `java.time.Instant#now`
      detekt-tr  SKIPPED   0.1 ms    the module has no classes yet
    $DETEKT_LINE
        3:7 UndocumentedPublicClass: EntanglerRegression is missing required documentation.
        4:9 UndocumentedPublicFunction: The function now is missing documentation.
    $NEIGHBOR
      spotless   OK        2.0 ms    
    """.trimIndent() + "\n"

class CheckOutputTest {
    @Test
    fun `preserves analyzer order for each file`() {
        val files = checked(OUTPUT)

        assertThat(files.keys).containsExactly(SCRATCH, NEIGHBOR).inOrder()
        assertThat(files.getValue(SCRATCH).keys).containsExactly("lint", "detekt-tr", "detekt").inOrder()
        assertThat(files.getValue(NEIGHBOR).keys).containsExactly("spotless")
    }

    @Test
    fun `keeps each analyzer's original line and parses its outcome`() {
        val analyzers = checked(OUTPUT).getValue(SCRATCH)

        assertThat(analyzers.getValue("lint").line).isEqualTo(LINT_LINE)
        assertThat(analyzers.getValue("detekt").line).isEqualTo(DETEKT_LINE)
        assertThat(analyzers.mapValues { it.value.outcome }).containsExactly("lint", "OK", "detekt-tr", "SKIPPED", "detekt", "OK")
    }

    @Test
    fun `groups findings under their analyzer`() {
        val analyzers = checked(OUTPUT).getValue(SCRATCH)

        assertThat(analyzers.getValue("lint").findings).containsExactly(Finding("NewApi", 4, 38))
        assertThat(analyzers.getValue("detekt-tr").findings).isEmpty()
        assertThat(analyzers.getValue("detekt").findings)
            .containsExactly(Finding("UndocumentedPublicClass", 3, 7), Finding("UndocumentedPublicFunction", 4, 9))
        assertThat(analyzers.getValue("detekt").reports("UndocumentedPublicClass")).isTrue()
        assertThat(analyzers.getValue("detekt").reports("NewApi")).isFalse()
    }

    @Test
    fun `ignores lines without a location under an analyzer`() {
        val analyzers = checked("$SCRATCH\n$LINT_LINE\n    declarations for that class\n    4:38 NewApi: Call\n").getValue(SCRATCH)

        assertThat(analyzers.getValue("lint").findings).containsExactly(Finding("NewApi", 4, 38))
    }

    @Test
    fun `lists no analyzers for a file that could not be checked`() {
        assertThat(checked("the agent left no file")).containsExactly("the agent left no file", emptyMap<String, Analysis>())
        assertThat(checked("")).isEmpty()
    }

    @Test
    fun `sorts and prints findings by rule, then line, then column`() {
        val findings = listOf(Finding("NewApi", 4, 38), Finding("NewApi", 4, 9), Finding("Deprecated", 9, 1), Finding("NewApi", 2, 50))

        assertThat(findings.sorted().toString()).isEqualTo("[('Deprecated', 9, 1), ('NewApi', 2, 50), ('NewApi', 4, 9), ('NewApi', 4, 38)]")
    }
}
