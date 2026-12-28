package com.toasttab.entangler.analyzer.api

import java.nio.file.Path
import java.util.Arrays

/**
 * An index of entries in a baseline file.
 *
 * @property head prefix for each slice
 * @property tail suffix for each slice
 * @property spans byte ranges of the entries in the file, grouped by key
 */
class BaselineIndex(
    val head: ByteArray,
    val tail: ByteArray,
    val spans: Map<String, List<LongRange>>
)

interface Baselines {
    /**
     * Returns a separate file containing only the entries in [baseline] listed under [key]. Calls [index] once per
     * version of the file to locate the entries.
     */
    fun slice(baseline: Path, key: String, index: (ByteArray) -> BaselineIndex): Path
}

/**
 * Returns the byte ranges of baseline entries grouped by key. [open] finds the next entry at or after a given offset. Each
 * range runs from the entry's start through the end of the next [close] marker. [keys] reads the entry's keys given the
 * start offsets of the entry and the closing marker.
 */
fun baselineSpans(bytes: ByteArray, open: (Int) -> Int, close: ByteArray, keys: (Int, Int) -> Collection<String>): Map<String, List<LongRange>> {
    val spans = mutableMapOf<String, MutableList<LongRange>>()
    var at = open(0)
    while (at >= 0) {
        val end = bytes.find(close, at)
        if (end < 0) {
            break
        }
        val span = at.toLong()..<end + close.size.toLong()
        keys(at, end).forEach { spans.getOrPut(it) { mutableListOf() } += span }
        at = open(end)
    }
    return spans
}

/** Returns the first offset at or after [from] where [marker] starts, or -1 if there's no match. */
fun ByteArray.find(marker: ByteArray, from: Int): Int {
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
