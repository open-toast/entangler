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

package com.toasttab.entangler.engine

internal class Holders(
    private val limit: Int
) {
    data class Held(
        val analyzer: String,
        val environment: String
    )

    private val held = LinkedHashMap<String, MutableSet<Held>>(INITIAL_CAPACITY, LOAD_FACTOR, true)

    val size: Int
        @Synchronized get() = held.size

    @Volatile
    var displaced = 0
        private set

    @Synchronized
    fun hold(holder: String, analyzer: String, environments: List<String>): Set<Held> {
        held.getOrPut(holder) { mutableSetOf() } += environments.map { Held(analyzer, it) }
        val freed = mutableSetOf<Held>()
        while (held.size > limit) {
            freed += held.remove(held.keys.first()).orEmpty()
            displaced++
        }
        return unheld(freed)
    }

    @Synchronized
    fun release(holder: String): Set<Held> =
        unheld(held.remove(holder).orEmpty())

    private fun unheld(freed: Set<Held>): Set<Held> =
        if (freed.isEmpty()) freed else freed - held.values.flatten().toSet()
}

private const val INITIAL_CAPACITY = 16
private const val LOAD_FACTOR = 0.75f
