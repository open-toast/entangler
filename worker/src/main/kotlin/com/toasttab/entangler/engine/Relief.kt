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

import java.lang.management.ManagementFactory
import java.lang.management.MemoryUsage

internal class Relief(
    private val metaspace: () -> MemoryUsage?,
    private val kept: () -> List<String>,
    private val trim: () -> Unit,
    private val shed: () -> Int,
    private val say: (String) -> Unit,
) {
    private var relievedAt = 0L

    @Synchronized
    fun check() {
        val usage = metaspace() ?: return
        if (usage.max <= 0 || usage.used * WHOLE < usage.max * SHARE) {
            relievedAt = 0
            return
        }
        if (usage.used <= relievedAt) {
            return
        }
        val again = relievedAt > 0
        relievedAt = usage.used
        val before = kept().joinToString(", ")
        trim()
        val loaders = shed()
        say(
            "class metadata is at ${usage.used / MEGABYTE} of ${usage.max / MEGABYTE} MB, so the sessions nothing is using " +
                "were closed (kept before: $before), and $loaders tool class loaders" + if (again) LOST else ""
        )
    }
}

internal fun metaspace(): MemoryUsage? =
    ManagementFactory.getMemoryPoolMXBeans().firstOrNull { it.name == METASPACE }?.usage

private const val METASPACE = "Metaspace"
private const val MEGABYTE = 1024 * 1024
private const val SHARE = 4
private const val WHOLE = 5
private const val LOST =
    ". It grew all the same. A worker that runs out ends at once and the next hook starts another, which has none of what " +
        "this one holds in memory: what each session's files held before, what each agent was told, and holds"
