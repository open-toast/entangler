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

import com.toasttab.entangler.engine.Relief
import com.toasttab.entangler.engine.Spared
import com.toasttab.entangler.engine.collected
import com.toasttab.entangler.engine.collectors
import com.toasttab.entangler.engine.heapAfterCollection

fun main(arguments: Array<String>) {
    val kept = mutableListOf<Array<ByteArray>>()
    if (arguments.single() == "promoted") {
        kept += megabytes(PROMOTED_MB)
        val start = collected()
        while (collected() < start + COLLECTIONS) {
            megabytes(1)
        }
        println(heapAfterCollection(collectors())?.used ?: 0)
        return
    }
    var dropped = 0
    val drop = {
        kept.clear()
        dropped += 1
    }
    val relief = Relief({ null }, { 0 }, { heapAfterCollection(collectors()) }, ::collected, { emptyList() }, drop, { Spared(0, 0) }, {})
    repeat((FILLS * Runtime.getRuntime().maxMemory() / (REQUEST_MB * MEGABYTE)).toInt()) {
        kept += megabytes(REQUEST_MB)
        relief.check()
    }
    println(dropped)
}

private fun megabytes(count: Int): Array<ByteArray> =
    Array(count * KILOBYTE) { ByteArray(KILOBYTE) }

internal const val PROMOTED_MB = 64
private const val COLLECTIONS = 40
private const val REQUEST_MB = 16
private const val FILLS = 6
private const val KILOBYTE = 1024
private const val MEGABYTE = 1024L * 1024
