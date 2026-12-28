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

package com.toasttab.entangler.evals

import java.nio.file.Path
import kotlin.io.path.exists

internal fun ran(rows: List<ResultRow>): List<ResultRow> =
    rows.filter { it.ran && it.turns > 0 }

internal fun spent(rows: List<ResultRow>): Double =
    rows.sumOf { it.cost ?: 0.0 }

internal fun expand(path: String, home: String): String =
    if (path == "~" || path.startsWith("~/")) home + path.drop(1) else path

internal fun real(path: Path): Path {
    val whole = path.toAbsolutePath().normalize()
    val existing = generateSequence(whole) { it.parent }.first { it.exists() }
    return existing.toRealPath().resolve(existing.relativize(whole))
}
