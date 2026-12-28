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
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.Formatting
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.api.UNFORMATTED
import com.toasttab.entangler.cli.Format
import com.toasttab.entangler.workspace.Worktrees
import org.junit.jupiter.api.Test
import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val UNTIDY = "class A  \n"
private const val TIDY = "class A\n"

class FormatTest {
    private val synced = SyncedRepository()
    private val file = synced.main.resolve("app/src/A.kt").also { it.parent.createDirectories() }
    private val seen = mutableListOf<Target>()

    private fun rewrite(formatter: (Target) -> Formatting): String =
        Format(
            Worktrees(Unwatched),
            synced.wirings(),
            listOf({
                Formatting.NotCovered
            }, { target -> formatter(target.also(seen::add)) })
        ).rewrite(file)

    @Test
    fun `writes the first matching formatter's output when it differs from the file`() {
        file.writeText(UNTIDY)

        assertThat(rewrite { Formatting.Done(TIDY, emptyList()) }).isEqualTo("app/src/A.kt: formatted\n")

        assertThat(file.readText()).isEqualTo(TIDY)
        assertThat(seen.single().relPath).isEqualTo("app/src/A.kt")
        assertThat(seen.single().content).isEqualTo(UNTIDY)
    }

    @Test
    fun `skips writing an already formatted file`() {
        file.writeText(TIDY)
        val written = Files.getLastModifiedTime(file)

        assertThat(rewrite { Formatting.Done(TIDY, emptyList()) }).isEqualTo("app/src/A.kt: already formatted\n")

        assertThat(Files.getLastModifiedTime(file)).isEqualTo(written)
    }

    @Test
    fun `preserves edits made while formatting a file`() {
        file.writeText(UNTIDY)

        val said =
            rewrite {
                file.writeText("class Other\n")
                Formatting.Done(TIDY, emptyList())
            }

        assertThat(said).isEqualTo("app/src/A.kt: changed while it was being formatted, so it was left as it is. Run the command again.\n")
        assertThat(file.readText()).isEqualTo("class Other\n")
    }

    @Test
    fun `lists unfixable formatting issues with their line numbers`() {
        file.writeText(UNTIDY)
        val wildcard = Finding("spotless", UNFORMATTED, "no wildcard imports", 1, 1)

        assertThat(rewrite { Formatting.Done(TIDY, listOf(wildcard)) })
            .isEqualTo("app/src/A.kt: formatted, but formatting cannot correct:\n  format: no wildcard imports\n    class A\n")
    }

    @Test
    fun `leaves files untouched if no formatter applies, formatting fails or they're outside all checkouts`() {
        file.writeText(UNTIDY)
        val outside = synced.base.resolve("loose/B.kt")

        assertThat(rewrite { Formatting.NotCovered }).isEqualTo("app/src/A.kt: no formatter of the build covers this file\n")
        assertThat(rewrite { Formatting.Unable("the step is not fetched") }).isEqualTo("app/src/A.kt: the step is not fetched\n")
        assertThat(rewrite { error("broke") }).startsWith("app/src/A.kt: java.lang.IllegalStateException: broke")
        assertThat(Format(Worktrees(Unwatched), synced.wirings(), emptyList()).rewrite(outside))
            .isEqualTo("$outside: not in a git checkout with a Gradle wrapper\n")
        assertThat(file.readText()).isEqualTo(UNTIDY)
    }
}
