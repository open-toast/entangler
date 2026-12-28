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
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

private const val SOURCE = "app/src/main/kotlin/com/example/todo/EntanglerRegression.kt"

class GradleReportsTest {
    @TempDir
    lateinit var temporary: Path

    private val worktree: Path
        get() = temporary.toRealPath()

    private fun report(content: String): Path =
        Files.createTempFile(worktree, "report", ".xml").also { it.writeText(content) }

    @Test
    fun `parses detekt errors by file, rule, line and column`() {
        val report =
            report(
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <checkstyle version="4.3">
                <file name="$SOURCE">
                    <error line="3" column="7" severity="error" message="Missing." source="detekt.UndocumentedPublicClass" />
                    <error line="6" column="42" severity="error" message="Safe call." source="detekt.UnnecessarySafeCall" />
                    <error line="4" column="9" severity="warning" message="Missing." source="detekt.UndocumentedPublicFunction" />
                </file>
                <file name="$worktree/app/src/main/kotlin/Absolute.kt">
                    <error line="1" column="2" severity="error" message="Long." source="detekt.style.MaxLineLength" />
                </file>
                <file name="app/src/main/kotlin/Warned.kt">
                    <error line="1" column="1" severity="warning" message="Long." source="detekt.MaxLineLength" />
                </file>
                </checkstyle>
                """.trimIndent()
            )

        assertThat(detektReport(report, worktree))
            .containsExactly(
                SOURCE,
                setOf(Finding("UndocumentedPublicClass", 3, 7), Finding("UnnecessarySafeCall", 6, 42)),
                "app/src/main/kotlin/Absolute.kt",
                setOf(Finding("MaxLineLength", 1, 2)),
            )
    }

    @Test
    fun `merges detekt errors for repeated entries of the same file`() {
        val report =
            report(
                """
                <checkstyle version="4.3">
                <file name="$SOURCE"><error line="3" column="7" severity="error" message="Missing." source="detekt.A" /></file>
                <file name="$SOURCE"><error line="4" column="8" severity="error" message="Missing." source="detekt.B" /></file>
                </checkstyle>
                """.trimIndent()
            )

        assertThat(detektReport(report, worktree)).containsExactly(SOURCE, setOf(Finding("A", 3, 7), Finding("B", 4, 8)))
    }

    @Test
    fun `groups lint errors and fatal issues by module-relative file path`() {
        val report =
            report(
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <issues format="6" by="lint 9.0.0">
                    <issue id="NewApi" severity="Error" message="Call requires API level 26">
                        <location file="src/main/kotlin/com/example/todo/EntanglerRegression.kt" line="4" column="38"/>
                    </issue>
                    <issue id="MissingClass" severity="Fatal" message="Class referenced in the manifest was not found">
                        <location file="$worktree/app/src/main/AndroidManifest.xml" line="5" column="9"/>
                    </issue>
                    <issue id="GradleDependency" severity="Warning" message="A newer version is available">
                        <location file="build.gradle.kts" line="20" column="5"/>
                    </issue>
                    <issue id="OldTargetApi" severity="Error" message="Not targeting the latest versions of Android">
                        <location file="build.gradle.kts"/>
                    </issue>
                    <issue id="LintError" severity="Error" message="No location"></issue>
                </issues>
                """.trimIndent()
            )

        assertThat(lintReport(report, worktree, "app"))
            .containsExactly(
                SOURCE,
                setOf(Finding("NewApi", 4, 38)),
                "app/src/main/AndroidManifest.xml",
                setOf(Finding("MissingClass", 5, 9)),
                "app/build.gradle.kts",
                setOf(Finding("OldTargetApi", 0, 0)),
            )
    }

    @Test
    fun `uses the first location of a lint issue`() {
        val report =
            report(
                """
                <issues format="6">
                    <issue id="DuplicateIds" severity="Error" message="Duplicate id">
                        <location file="src/main/res/layout/a.xml" line="7" column="3">
                            <location file="src/main/res/layout/b.xml" line="9" column="1"/>
                        </location>
                        <location file="src/main/res/layout/c.xml" line="2" column="2"/>
                    </issue>
                </issues>
                """.trimIndent()
            )

        assertThat(lintReport(report, worktree, "app")).containsExactly("app/src/main/res/layout/a.xml", setOf(Finding("DuplicateIds", 7, 3)))
    }

    @Test
    fun `returns nothing for reports without errors`() {
        assertThat(detektReport(report("<checkstyle version=\"4.3\"></checkstyle>"), worktree)).isEmpty()
        assertThat(lintReport(report("<issues format=\"6\"></issues>"), worktree, "app")).isEmpty()
    }
}
