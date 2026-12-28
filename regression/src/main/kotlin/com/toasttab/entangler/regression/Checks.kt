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
        print("${if (held) "ok  " else "FAIL"}  $what")
        if (!held) {
            failed++
            detail.toString().trimEnd().split("\n").take(DETAIL_LINES).forEach { print("        " + it.take(DETAIL_WIDTH)) }
        }
        return held
    }

    fun finish(): Int {
        print(if (failed == 0) "all held" else "$failed did not hold")
        return if (failed == 0) 0 else 1
    }
}

private const val DETAIL_LINES = 12
private const val DETAIL_WIDTH = 200
