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

package com.toasttab.entangler.session

internal class AtEnd<F>(
    val file: F,
    val holding: Boolean,
    val waiting: Boolean,
    val gone: Boolean,
    val unanalyzed: Unanalyzed?,
    val retrying: Boolean,
    val told: Boolean,
)

internal class Ending<F>(
    val holding: List<F>,
    val waiting: List<F>,
    val unanalyzed: Int,
    val untold: List<Pair<F, Unanalyzed>>,
    val late: List<F>,
    val undone: List<F>,
    val passed: Int,
)

internal fun <F> conclude(files: List<AtEnd<F>>, unfinished: List<F>, named: (F) -> Boolean): Ending<F> {
    val holding = files.filter { it.holding }.map { it.file }
    val waiting = files.filter { it.waiting }.map { it.file }
    val unsaid = files.filter { !it.holding && it.unanalyzed != null }
    val retried = unsaid.filter { it.unanalyzed?.unsettled == true && it.retrying }.map { it.file }
    val untold =
        unsaid
            .filter { !it.told && it.file !in retried && !(it.unanalyzed?.unsettled == true && named(it.file)) }
            .mapNotNull { fact -> fact.unanalyzed?.let { fact.file to it } }
    val covered = (holding + waiting + files.filter { it.gone }.map { it.file }).toSet()
    val late = (unfinished + retried).distinct()
    val undone = late.filter { !named(it) } - covered
    return Ending(holding, waiting, unsaid.size, untold, late, undone, (late - covered).size - undone.size)
}
