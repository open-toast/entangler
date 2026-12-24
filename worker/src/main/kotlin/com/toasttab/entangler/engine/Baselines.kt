package com.toasttab.entangler.engine

import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.createDirectories
import kotlin.io.path.exists

internal class Baselines(private val scratch: Path) {
    private class Index(val stamp: String, val head: String, val tail: String, val ranges: Map<String, LongArray>)

    private val indexes = HashMap<Path, Index>()

    fun detekt(baseline: Path, fileName: String): Path =
        slice(baseline, fileName, ::indexDetekt)

    fun lint(baseline: Path, relPath: String): Path =
        slice(baseline, relPath, ::indexLint)

    @Synchronized
    private fun slice(baseline: Path, key: String, build: (String, String) -> Index): Path {
        val stamp = stamp(baseline)
        val index = indexes[baseline]?.takeIf { it.stamp == stamp } ?: build(stamp, Files.readString(baseline, Charsets.ISO_8859_1)).also { indexes[baseline] = it }
        val slice = scratch.resolve("baseline/${sha256("$stamp|$key").take(24)}.xml")
        if (slice.exists()) {
            return slice
        }
        slice.parent.createDirectories()
        val pending = slice.resolveSibling("${slice.fileName}.${Thread.currentThread().threadId()}")
        Files.newOutputStream(pending).use { out ->
            out.write(index.head.toByteArray(Charsets.ISO_8859_1))
            val ranges = index.ranges[key]
            if (ranges != null) {
                RandomAccessFile(baseline.toFile(), "r").use { source ->
                    for (i in ranges.indices step 2) {
                        val chunk = ByteArray((ranges[i + 1] - ranges[i]).toInt())
                        source.seek(ranges[i])
                        source.readFully(chunk)
                        out.write(chunk)
                        out.write('\n'.code)
                    }
                }
            }
            out.write(index.tail.toByteArray(Charsets.ISO_8859_1))
        }
        Files.move(pending, slice, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        return slice
    }

    private fun indexDetekt(stamp: String, text: String): Index {
        val ranges = HashMap<String, MutableList<Long>>()
        var at = text.indexOf("<ID>")
        while (at >= 0) {
            val end = text.indexOf("</ID>", at)
            if (end < 0) {
                break
            }
            val firstColon = text.indexOf(':', at)
            val secondColon = text.indexOf(':', firstColon + 1)
            if (firstColon in at..<end && secondColon in firstColon..<end) {
                ranges.getOrPut(text.substring(firstColon + 1, secondColon)) { ArrayList() }.apply {
                    add(at.toLong())
                    add(end + 5L)
                }
            }
            at = text.indexOf("<ID>", end)
        }
        return Index(stamp, DETEKT_HEAD, DETEKT_TAIL, ranges.mapValues { it.value.toLongArray() })
    }

    private fun indexLint(stamp: String, text: String): Index {
        val ranges = HashMap<String, MutableList<Long>>()
        val first = text.indexOf("<issue ")
        var at = first
        while (at >= 0) {
            val end = text.indexOf("</issue>", at)
            if (end < 0) {
                break
            }
            val keys = HashSet<String>()
            var file = text.indexOf(" file=\"", at)
            while (file in at..<end) {
                val close = text.indexOf('"', file + 7)
                keys.add(text.substring(file + 7, close))
                file = text.indexOf(" file=\"", close)
            }
            for (key in keys) {
                ranges.getOrPut(key) { ArrayList() }.apply {
                    add(at.toLong())
                    add(end + 8L)
                }
            }
            at = text.indexOf("<issue ", end)
        }
        val head = if (first >= 0) text.substring(0, first) else text.substringBefore("</issues>")
        return Index(stamp, head, "</issues>\n", ranges.mapValues { it.value.toLongArray() })
    }
}

private const val DETEKT_HEAD = "<?xml version=\"1.0\" ?>\n<SmellBaseline>\n<ManuallySuppressedIssues></ManuallySuppressedIssues>\n<CurrentIssues>\n"
private const val DETEKT_TAIL = "</CurrentIssues>\n</SmellBaseline>\n"
