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

import com.sun.management.GarbageCollectorMXBean
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import java.lang.management.MemoryUsage

internal class Relief(
    private val metaspace: () -> MemoryUsage?,
    private val unloaded: () -> Long,
    private val heap: () -> MemoryUsage?,
    private val collected: () -> Long,
    private val kept: () -> List<String>,
    private val trim: () -> Unit,
    private val shed: () -> Spared,
    private val say: (String) -> Unit,
) {
    private var unloadedAt: Long? = null
    private var unreleased = false
    private var failed: String? = null
    private var collectedAt: Long? = null
    private var unfreed: String? = null

    @Synchronized
    fun check() {
        crowded()
        short()
    }

    private fun short() {
        val usage = heap() ?: return
        if (usage.max <= 0 || usage.used * WHOLE < usage.max * SHARE) {
            collectedAt = null
            return
        }
        val now = collected()
        val before = collectedAt
        if (before == now) {
            return
        }
        val at = "the heap held ${usage.used / MEGABYTE} of ${usage.max / MEGABYTE} MB after it was last collected"
        val held: String
        try {
            held = kept().joinToString(", ")
            trim()
        } catch (failure: Exception) {
            if (failure.toString() != unfreed) {
                unfreed = failure.toString()
                say("$at and releasing it failed, which is tried again: $failure")
            }
            return
        }
        unfreed = null
        collectedAt = now
        if (before == null) {
            say("$at, so the sessions nothing is using were closed (kept before: $held), and are after each collection that leaves it so")
        }
    }

    private fun crowded() {
        val usage = metaspace() ?: return
        if (usage.max <= 0 || usage.used * WHOLE < usage.max * SHARE) {
            unloadedAt = null
            unreleased = false
            return
        }
        val now = unloaded()
        val before = unloadedAt
        if (before == now) {
            return
        }
        val loaders: Spared
        val held: String
        try {
            held = kept().joinToString(", ")
            trim()
            loaders = shed()
        } catch (failure: Exception) {
            if (failure.toString() != failed) {
                failed = failure.toString()
                say(
                    "class metadata is at ${usage.used / MEGABYTE} of ${usage.max / MEGABYTE} MB and releasing it failed, which is tried again: $failure"
                )
            }
            return
        }
        failed = null
        unloadedAt = now
        if (loaders.closed == 0 && unreleased) {
            return
        }
        unreleased = loaders.closed == 0
        say(
            "class metadata is at ${usage.used / MEGABYTE} of ${usage.max / MEGABYTE} MB, so the sessions nothing is using " +
                "were closed (kept before: $held), and " + told(loaders) + if (before != null) LOST else ""
        )
    }

    private fun told(loaders: Spared): String =
        when {
            loaders.closed == 0 && loaders.left > 0 -> "no tool class loader: requests have asked for all ${loaders.left} $ASKED"
            loaders.left > 0 -> "${loaders.closed} tool class loaders, leaving ${loaders.left} $LEFT"
            else -> "${loaders.closed} tool class loaders"
        }
}

internal fun metaspace(): MemoryUsage? =
    ManagementFactory.getMemoryPoolMXBeans().firstOrNull { it.name == METASPACE }?.usage

internal fun heapAfterCollection(collectors: List<GarbageCollectorMXBean>): MemoryUsage? {
    val parts = ManagementFactory.getMemoryPoolMXBeans().filter { it.type == MemoryType.HEAP }.mapNotNull { left(it.name, collectors) }
    if (parts.isEmpty()) {
        return null
    }
    val used = parts.sum()
    return MemoryUsage(0, used, used, maxOf(used, Runtime.getRuntime().maxMemory()))
}

private fun left(part: String, collectors: List<GarbageCollectorMXBean>): Long? =
    collectors
        .filter { part in it.memoryPoolNames }
        .mapNotNull { it.lastGcInfo }
        .maxByOrNull { it.endTime }
        ?.memoryUsageAfterGc
        ?.getValue(part)
        ?.used

internal fun collectors(): List<GarbageCollectorMXBean> =
    ManagementFactory.getPlatformMXBeans(GarbageCollectorMXBean::class.java)

internal fun collected(): Long =
    ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionCount.coerceAtLeast(0) }

internal fun unloaded(): Long =
    ManagementFactory.getClassLoadingMXBean().unloadedClassCount

private const val METASPACE = "Metaspace"
private const val MEGABYTE = 1024 * 1024
private const val SHARE = 4
private const val WHOLE = 5
private const val LEFT = "that requests have asked for since class metadata was last released"
private const val ASKED =
    "since class metadata was last released, and one closed now would be loaded a second time before the JVM unloads the " +
        "first. Closed sessions free next to no class metadata, so nothing here can release more while every loader is asked for"
private const val LOST =
    ". The JVM has unloaded classes since and it is still that much. A worker that runs out ends at once and the next hook " +
        "starts another, which has none of what " +
        "this one holds in memory: what each session's files held before, what each agent was told, and holds"
