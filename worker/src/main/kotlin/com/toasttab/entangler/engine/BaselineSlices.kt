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

import com.toasttab.entangler.Disk
import com.toasttab.entangler.analyzer.api.BaselineIndex
import com.toasttab.entangler.analyzer.api.Baselines
import com.toasttab.entangler.analyzer.api.sha256
import java.io.EOFException
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.channels.WritableByteChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.io.path.outputStream

internal class BaselineSlices(
    private val scratch: Path,
    private val disk: Disk
) : Baselines {
    private class Index(
        val stamp: String,
        val entries: BaselineIndex
    ) {
        val slices = ConcurrentHashMap<String, Path>()
    }

    private val indexes = ConcurrentHashMap<Path, Index>()

    @OptIn(ExperimentalPathApi::class)
    fun clear() {
        scratch.resolve("baseline").deleteRecursively()
    }

    override fun slice(baseline: Path, key: String, index: (ByteArray) -> BaselineIndex): Path {
        val stamp = disk.stamp(baseline)
        val read =
            indexes[baseline]?.takeIf { it.stamp == stamp }
                ?: checkNotNull(
                    indexes.compute(baseline) { _, known ->
                        known?.takeIf { it.stamp == stamp }
                            ?: Index(stamp, index(Files.readAllBytes(baseline)))
                    }
                )
        val name = if (key in read.entries.spans) key else NO_ENTRIES
        return read.slices[name] ?: read.slices.computeIfAbsent(name) { write(baseline, read, name) }
    }

    private fun write(baseline: Path, index: Index, key: String): Path {
        val slice = scratch.resolve("baseline/${sha256("${index.stamp}|$key").take(24)}.xml")
        slice.parent.createDirectories()
        slice.outputStream().buffered().use { out ->
            out.write(index.entries.head)
            val spans = index.entries.spans[key].orEmpty()
            if (spans.isNotEmpty()) {
                val sink = Channels.newChannel(out)
                FileChannel.open(baseline, StandardOpenOption.READ).use { source ->
                    for (span in spans) {
                        source.copy(span.first, span.last + 1, sink)
                        out.write('\n'.code)
                    }
                }
            }
            out.write(index.entries.tail)
        }
        return slice
    }
}

private fun FileChannel.copy(start: Long, end: Long, sink: WritableByteChannel) {
    var position = start
    while (position < end) {
        val copied = transferTo(position, end - position, sink)
        if (copied <= 0) {
            throw EOFException("the baseline ends at $position, before the entry's end at $end")
        }
        position += copied
    }
}

private const val NO_ENTRIES = ""
