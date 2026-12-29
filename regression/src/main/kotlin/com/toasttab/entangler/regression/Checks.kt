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

internal class Checks(
    val print: (String) -> Unit
) {
    private var failed = 0

    fun expect(held: Boolean, what: String, detail: Any? = ""): Boolean {
        print((if (held) HELD else FAILED) + what)
        if (!held) {
            failed++
            detail.toString().trimEnd().split("\n").take(DETAIL_LINES).forEach { print(DETAIL + it.take(DETAIL_WIDTH)) }
        }
        return held
    }

    fun finish(): Int {
        print(if (failed == 0) "all held" else "$failed did not hold")
        return if (failed == 0) 0 else 1
    }
}

/** A check result as printed by the command, including [what] it checked, whether the condition [held], and the [detail] printed on failure. */
data class Outcome(
    val what: String,
    val held: Boolean,
    val detail: String,
)

/** Returns the check results the command [printed], in execution order. */
fun outcomes(printed: String): List<Outcome> {
    val found = mutableListOf<Outcome>()
    printed.lineSequence().forEach { line ->
        when {
            line.startsWith(HELD) -> found += Outcome(line.removePrefix(HELD), true, "")

            line.startsWith(FAILED) -> found += Outcome(line.removePrefix(FAILED), false, "")

            line.startsWith(DETAIL) && found.lastOrNull()?.held == false -> {
                val last = found.removeLast()
                found += last.copy(detail = (last.detail + "\n" + line.removePrefix(DETAIL)).trimStart('\n'))
            }
        }
    }
    return found
}

private const val HELD = "ok    "
private const val FAILED = "FAIL  "
private const val DETAIL = "        "
private const val DETAIL_LINES = 12
private const val DETAIL_WIDTH = 200
