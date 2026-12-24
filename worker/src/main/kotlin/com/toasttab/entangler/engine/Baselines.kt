package com.toasttab.entangler.engine

import com.toasttab.entangler.Disk
import com.toasttab.entangler.sha256
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively

internal class Baselines(private val scratch: Path, private val disk: Disk) {
    private class Span(val start: Long, val end: Long)

    private class Index(val stamp: String, val head: String, val tail: String, val spans: Map<String, List<Span>>) {
        val slices = ConcurrentHashMap<String, Path>()
    }

    private val indexes = ConcurrentHashMap<Path, Index>()
    private val writing = ReentrantLock()

    fun detekt(baseline: Path, fileName: String): Path =
        slice(baseline, fileName, ::indexDetekt)

    fun lint(baseline: Path, relPath: String): Path =
        slice(baseline, relPath, ::indexLint)

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    fun clear() {
        scratch.resolve("baseline").deleteRecursively()
    }

    private fun slice(baseline: Path, key: String, build: (String, String) -> Index): Path {
        val stamp = disk.stamp(baseline)
        indexes[baseline]?.takeIf { it.stamp == stamp }?.slices?.get(key)?.let { return it }
        return write(baseline, stamp, key, build)
    }

    private fun write(baseline: Path, stamp: String, key: String, build: (String, String) -> Index): Path =
        writing.withLock {
            val index = indexes[baseline]?.takeIf { it.stamp == stamp } ?: build(stamp, Files.readString(baseline, Charsets.ISO_8859_1)).also { indexes[baseline] = it }
            index.slices[key]?.let { return it }
            val slice = scratch.resolve("baseline/${sha256("$stamp|$key").take(24)}.xml")
            slice.parent.createDirectories()
            val pending = slice.resolveSibling("${slice.fileName}.${Thread.currentThread().threadId()}")
            Files.newOutputStream(pending).use { out ->
                out.write(index.head.toByteArray(Charsets.ISO_8859_1))
                val spans = index.spans[key].orEmpty()
                if (spans.isNotEmpty()) {
                    RandomAccessFile(baseline.toFile(), "r").use { source ->
                        for (span in spans) {
                            val chunk = ByteArray((span.end - span.start).toInt())
                            source.seek(span.start)
                            source.readFully(chunk)
                            out.write(chunk)
                            out.write('\n'.code)
                        }
                    }
                }
                out.write(index.tail.toByteArray(Charsets.ISO_8859_1))
            }
            Files.move(pending, slice, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            index.slices[key] = slice
            slice
        }

    private fun indexDetekt(stamp: String, text: String): Index {
        val spans = mutableMapOf<String, MutableList<Span>>()
        var at = text.indexOf("<ID>")
        while (at >= 0) {
            val end = text.indexOf("</ID>", at)
            if (end < 0) {
                break
            }
            val firstColon = text.indexOf(':', at)
            val secondColon = text.indexOf(':', firstColon + 1)
            if (firstColon in at..<end && secondColon in firstColon..<end) {
                spans.getOrPut(text.substring(firstColon + 1, secondColon)) { mutableListOf() } += Span(at.toLong(), end + 5L)
            }
            at = text.indexOf("<ID>", end)
        }
        return Index(stamp, DETEKT_HEAD, DETEKT_TAIL, spans)
    }

    private fun indexLint(stamp: String, text: String): Index {
        val spans = mutableMapOf<String, MutableList<Span>>()
        val first = text.indexOf("<issue ")
        var at = first
        while (at >= 0) {
            val end = text.indexOf("</issue>", at)
            if (end < 0) {
                break
            }
            val keys = mutableSetOf<String>()
            var file = text.indexOf(" file=\"", at)
            while (file in at..<end) {
                val close = text.indexOf('"', file + 7)
                keys.add(text.substring(file + 7, close))
                file = text.indexOf(" file=\"", close)
            }
            for (key in keys) {
                spans.getOrPut(key) { mutableListOf() } += Span(at.toLong(), end + 8L)
            }
            at = text.indexOf("<issue ", end)
        }
        val head = if (first >= 0) text.substring(0, first) else text.substringBefore("</issues>")
        return Index(stamp, head, "</issues>\n", spans)
    }
}

private const val DETEKT_HEAD = "<?xml version=\"1.0\" ?>\n<SmellBaseline>\n<ManuallySuppressedIssues></ManuallySuppressedIssues>\n<CurrentIssues>\n"
private const val DETEKT_TAIL = "</CurrentIssues>\n</SmellBaseline>\n"
