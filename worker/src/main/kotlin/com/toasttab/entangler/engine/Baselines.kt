package com.toasttab.entangler.engine

import com.toasttab.entangler.Disk
import com.toasttab.entangler.sha256
import java.io.EOFException
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.channels.WritableByteChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.Arrays
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.io.path.outputStream

internal class Baselines(
    private val scratch: Path,
    private val disk: Disk
) {
    private class Span(
        val start: Long,
        val end: Long
    )

    private class Index(
        val stamp: String,
        val head: ByteArray,
        val tail: ByteArray,
        val spans: Map<String, List<Span>>
    ) {
        val slices = ConcurrentHashMap<String, Lazy<Path>>()
    }

    private val indexes = ConcurrentHashMap<Path, Index>()

    fun detekt(baseline: Path, fileName: String): Path =
        slice(baseline, fileName, ::indexDetekt)

    fun lint(baseline: Path, relPath: String): Path =
        slice(baseline, relPath, ::indexLint)

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    fun clear() {
        scratch.resolve("baseline").deleteRecursively()
    }

    private fun slice(baseline: Path, key: String, build: (String, ByteArray) -> Index): Path {
        val stamp = disk.stamp(baseline)
        val index =
            indexes[baseline]?.takeIf { it.stamp == stamp }
                ?: indexes.compute(baseline) { _, known -> known?.takeIf { it.stamp == stamp } ?: build(stamp, Files.readAllBytes(baseline)) }!!
        val name = if (key in index.spans) key else NO_ENTRIES
        return (index.slices[name] ?: index.slices.computeIfAbsent(name) { lazy { write(baseline, index, name) } }).value
    }

    private fun write(baseline: Path, index: Index, key: String): Path {
        val slice = scratch.resolve("baseline/${sha256("${index.stamp}|$key").take(24)}.xml")
        slice.parent.createDirectories()
        slice.outputStream().buffered().use { out ->
            out.write(index.head)
            val spans = index.spans[key].orEmpty()
            if (spans.isNotEmpty()) {
                val sink = Channels.newChannel(out)
                FileChannel.open(baseline, StandardOpenOption.READ).use { source ->
                    for (span in spans) {
                        source.copy(span.start, span.end, sink)
                        out.write('\n'.code)
                    }
                }
            }
            out.write(index.tail)
        }
        return slice
    }

    private fun indexDetekt(stamp: String, bytes: ByteArray): Index {
        val spans = mutableMapOf<String, MutableList<Span>>()
        var at = bytes.indexOf(ID_OPEN, 0)
        while (at >= 0) {
            val end = bytes.indexOf(ID_CLOSE, at)
            if (end < 0) {
                break
            }
            val firstColon = bytes.indexOf(COLON, at)
            val secondColon = bytes.indexOf(COLON, firstColon + 1)
            if (firstColon in at..<end && secondColon in firstColon..<end) {
                spans.getOrPut(bytes.decodeToString(firstColon + 1, secondColon)) { mutableListOf() } +=
                    Span(at.toLong(), end + ID_CLOSE.size.toLong())
            }
            at = bytes.indexOf(ID_OPEN, end)
        }
        return Index(stamp, DETEKT_HEAD, DETEKT_TAIL, spans)
    }

    private fun indexLint(stamp: String, bytes: ByteArray): Index {
        val spans = mutableMapOf<String, MutableList<Span>>()
        val first = bytes.indexOf(ISSUE_OPEN, 0)
        var at = first
        while (at >= 0) {
            val end = bytes.indexOf(ISSUE_CLOSE, at)
            if (end < 0) {
                break
            }
            val keys = mutableSetOf<String>()
            var file = bytes.indexOf(FILE, at)
            while (file in at..<end) {
                val close = bytes.indexOf(QUOTE, file + FILE.size)
                if (close < 0) {
                    break
                }
                keys += bytes.decodeToString(file + FILE.size, close)
                file = bytes.indexOf(FILE, close)
            }
            for (key in keys) {
                spans.getOrPut(key) { mutableListOf() } += Span(at.toLong(), end + ISSUE_CLOSE.size.toLong())
            }
            at = bytes.indexOf(ISSUE_OPEN, end)
        }
        val headEnd = if (first >= 0) first else bytes.indexOf(ISSUES_CLOSE, 0).takeIf { it >= 0 } ?: bytes.size
        return Index(stamp, bytes.copyOf(headEnd), LINT_TAIL, spans)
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

private fun ByteArray.indexOf(marker: ByteArray, from: Int): Int {
    val first = marker[0]
    val last = size - marker.size
    var at = from
    while (at <= last) {
        if (this[at] == first && Arrays.equals(this, at, at + marker.size, marker, 0, marker.size)) {
            return at
        }
        at++
    }
    return -1
}

private fun ByteArray.indexOf(byte: Byte, from: Int): Int {
    var at = from
    while (at < size) {
        if (this[at] == byte) {
            return at
        }
        at++
    }
    return -1
}

private const val NO_ENTRIES = ""
private const val COLON = ':'.code.toByte()
private const val QUOTE = '"'.code.toByte()
private val ID_OPEN = "<ID>".toByteArray()
private val ID_CLOSE = "</ID>".toByteArray()
private val ISSUE_OPEN = "<issue ".toByteArray()
private val ISSUE_CLOSE = "</issue>".toByteArray()
private val ISSUES_CLOSE = "</issues>".toByteArray()
private val FILE = " file=\"".toByteArray()
private val DETEKT_HEAD =
    ("<?xml version=\"1.0\" ?>\n<SmellBaseline>\n" + "<ManuallySuppressedIssues></ManuallySuppressedIssues>\n<CurrentIssues>\n").toByteArray()
private val DETEKT_TAIL = "</CurrentIssues>\n</SmellBaseline>\n".toByteArray()
private val LINT_TAIL = "</issues>\n".toByteArray()
