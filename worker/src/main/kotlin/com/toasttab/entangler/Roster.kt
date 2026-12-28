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

import com.toasttab.entangler.analyzer.api.Analyzer
import com.toasttab.entangler.analyzer.api.Ground
import com.toasttab.entangler.analyzer.api.SectionParser

internal class Roster(
    val parsers: List<SectionParser>,
    load: () -> List<Analyzer>
) {
    val analyzers: List<Analyzer> by lazy { load().sortedByDescending { it.cost } }
    private val byId by lazy { analyzers.associateBy { it.id } }
    private val under by lazy { analyzers.associate { it.id to under(it) } }

    fun of(id: String): Analyzer? =
        byId[id]

    fun establishes(id: String, ground: Ground): Boolean =
        byId[id]?.establishes?.contains(ground) == true

    fun compiles(id: String): Boolean =
        byId[id]?.let { Ground.COMPILES in it.establishes || Ground.COMPILES in it.restsOn } == true

    fun under(id: String): List<Pair<Ground, String>> =
        under[id] ?: sources

    fun grounded(asked: Collection<String>): Set<String> {
        val all = asked.toMutableSet()
        val unseen = ArrayDeque(asked)
        while (unseen.isNotEmpty()) {
            under(unseen.removeFirst()).map { it.second }.filter(all::add).forEach(unseen::add)
        }
        return all
    }

    private val sources by lazy { establishing(setOf(Ground.SOURCE), null) }

    private fun under(analyzer: Analyzer): List<Pair<Ground, String>> =
        establishing(analyzer.restsOn, analyzer.id)

    private fun establishing(grounds: Set<Ground>, but: String?): List<Pair<Ground, String>> =
        grounds.sorted().flatMap { ground -> analyzers.filter { ground in it.establishes && it.id != but }.map { ground to it.id } }
}
