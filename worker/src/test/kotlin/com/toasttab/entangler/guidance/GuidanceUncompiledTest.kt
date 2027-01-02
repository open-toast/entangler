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

package com.toasttab.entangler.guidance

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.readLines
import kotlin.io.path.writeText

private const val READ_UNRESOLVED =
    "$SOURCE has compiler errors here (1 compiler errors), and lint read the names in them as unresolved. What lint found in it " +
        "is what it finds in the file as it is. A check that needs one of those names may find something else once the file " +
        "compiles.\n"

private fun escaped(text: String): String =
    text.replace("\n", "\\n")

internal class GuidanceUncompiledTest(
    @TempDir temporary: Path
) : GuidanceSetup(temporary) {
    private fun change(content: String): String {
        typed.on = true
        sync()
        synced.main.resolve(SOURCE).writeText(UNHARDCODED)
        synced.git("commit", "--quiet", "-am", "linted")
        synced.main.resolve(SOURCE).writeText(content)
        val edit = hook("PostToolUse", EDIT)
        settle()
        return edit + hook("UserPromptSubmit")
    }

    @Test
    fun `includes lint findings and compiler errors in the next reply when type resolution fails to compile`() {
        val told = change(HARDCODED)
        val recorded = events.file.readLines().joinToString("\n")

        assertThat(told).contains(escaped("  4:1 lint Hardcoded: names a currency\n"))
        assertThat(told).contains(escaped(READ_UNRESOLVED))
        assertThat(recorded).doesNotContain(""""withheld":1""")
        assertThat(recorded).contains(""""analyzer":"lint","rule":"Hardcoded"""")
    }

    @Test
    fun `lint findings block the end of the turn and include compiler errors if type resolution fails`() {
        change(HARDCODED)

        val reason = holding(hook("Stop"))

        assertThat(reason).isEqualTo(
            naming(SOURCE, "3:1 kotlin NO_VALUE_FOR_PARAMETER: No value passed", "4:1 lint Hardcoded: names a currency") + READ_UNRESOLVED
        )
    }

    @Test
    fun `withholds lint findings and flags the file as pending when it compiles against stale classes`() {
        val told = change(HARDCODED.replace("mistyped()", "Stale()"))
        val recorded = events.file.readLines().joinToString("\n")
        val end = hook("Stop")

        assertThat(told + end).doesNotContain("Hardcoded")
        assertThat(told).contains("$SOURCE uses classes that are behind their sources: the debug test fixtures of lib ($STALE_SOURCE)")
        assertThat(recorded).contains(""""withheld":1""")
    }
}
