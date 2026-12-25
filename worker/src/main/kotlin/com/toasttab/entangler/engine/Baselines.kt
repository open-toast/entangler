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
        val slices = ConcurrentHashMap<String, Path>()
    }

    private val indexes = ConcurrentHashMap<Path, Index>()

    fun detekt(baseline: Path, fileName: String): Path =
        slice(baseline, fileName, ::indexDetekt)

    /**
     * Matching the full [relPath] here would miss entries relative to a module instead of the checkout. Leave path
     * matching to lint.
     */
    fun lint(baseline: Path, relPath: String): Path =
        slice(baseline, relPath.substringAfterLast('/'), ::indexLint)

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
        return index.slices[name] ?: index.slices.computeIfAbsent(name) { write(baseline, index, name) }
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
        val spans =
            spans(bytes, { bytes.indexOf(ID_OPEN, it) }, ID_CLOSE) { at, end ->
                val firstColon = bytes.indexOf(COLON, at)
                val secondColon = bytes.indexOf(COLON, firstColon + 1)
                if (firstColon in at..<end &&
                    secondColon in firstColon..<end
                ) {
                    listOf(bytes.decodeToString(firstColon + 1, secondColon))
                } else {
                    emptyList()
                }
            }
        return Index(stamp, DETEKT_HEAD, DETEKT_TAIL, spans)
    }

    private fun indexLint(stamp: String, bytes: ByteArray): Index {
        val spans =
            spans(bytes, { issue(bytes, it) }, ISSUE_CLOSE) { at, end ->
                generateSequence(bytes.indexOf(FILE, at)) {
                    bytes.indexOf(FILE, it + FILE.size)
                }.takeWhile { it in at..<end }.mapNotNull { file ->
                    val close = bytes.indexOf(QUOTE, file + FILE.size)
                    if (close < 0) null else bytes.decodeToString(file + FILE.size, close).substringAfterLast('/')
                }.toSet()
            }
        val headEnd = issue(bytes, 0).takeIf { it >= 0 } ?: bytes.indexOf(ISSUES_CLOSE, 0).takeIf { it >= 0 } ?: bytes.size
        return Index(stamp, bytes.copyOf(headEnd), LINT_TAIL, spans)
    }

    private fun spans(bytes: ByteArray, open: (Int) -> Int, close: ByteArray, keys: (Int, Int) -> Collection<String>): Map<String, List<Span>> {
        val spans = mutableMapOf<String, MutableList<Span>>()
        var at = open(0)
        while (at >= 0) {
            val end = bytes.indexOf(close, at)
            if (end < 0) {
                break
            }
            val span = Span(at.toLong(), end + close.size.toLong())
            keys(at, end).forEach { spans.getOrPut(it) { mutableListOf() } += span }
            at = open(end)
        }
        return spans
    }

    private fun issue(bytes: ByteArray, from: Int): Int {
        var at = bytes.indexOf(ISSUE_OPEN, from)
        while (at >= 0 && bytes.getOrNull(at + ISSUE_OPEN.size)?.toInt()?.toChar()?.isWhitespace() != true) {
            at = bytes.indexOf(ISSUE_OPEN, at + 1)
        }
        return at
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

private const val NO_ENTRIES = ""
private val COLON = ":".toByteArray()
private val QUOTE = "\"".toByteArray()
private val ID_OPEN = "<ID>".toByteArray()
private val ID_CLOSE = "</ID>".toByteArray()
private val ISSUE_OPEN = "<issue".toByteArray()
private val ISSUE_CLOSE = "</issue>".toByteArray()
private val ISSUES_CLOSE = "</issues>".toByteArray()
private val FILE = " file=\"".toByteArray()
private val DETEKT_HEAD =
    ("<?xml version=\"1.0\" ?>\n<SmellBaseline>\n" + "<ManuallySuppressedIssues></ManuallySuppressedIssues>\n<CurrentIssues>\n").toByteArray()
private val DETEKT_TAIL = "</CurrentIssues>\n</SmellBaseline>\n".toByteArray()
private val LINT_TAIL = "</issues>\n".toByteArray()
