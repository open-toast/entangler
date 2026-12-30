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

package com.toasttab.entangler.analyzer.detekt

import com.toasttab.entangler.analyzer.api.COMPILER
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.SHOWN_LENGTH
import com.toasttab.entangler.analyzer.api.tool.CompileError

/**
 * When [generating] is true, filtering out just the lines with unresolved references can leave spurious errors elsewhere
 * in the file. Missing generated code can prevent the compiler from inferring types on other lines.
 */
internal fun compilerFindings(errors: List<CompileError>, generating: Boolean): List<Finding> {
    if (generating && errors.any { error -> UNGENERATED.any(error.kind::startsWith) }) {
        return emptyList()
    }
    return errors
        .map { Finding(COMPILER, it.kind, it.message.replace(LINE_BREAKS, " ").take(SHOWN_LENGTH), it.line, it.column) }
        .sortedWith(compareBy({ it.line }, { it.column }, { it.rule }))
}

private val UNGENERATED = listOf("UNRESOLVED", "MISSING_DEPENDENCY")

internal val LINE_BREAKS = Regex("\\s*\\R\\s*")
