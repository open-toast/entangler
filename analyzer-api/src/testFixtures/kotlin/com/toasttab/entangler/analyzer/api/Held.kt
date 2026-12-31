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

package com.toasttab.entangler.analyzer.api

import com.sun.management.HotSpotDiagnosticMXBean
import java.lang.management.ManagementFactory
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import javax.management.ObjectName
import kotlin.io.path.deleteIfExists

private val numbers = AtomicLong()

class Watched(
    target: Any
) : WeakReference<Any>(target) {
    val number: Long = numbers.incrementAndGet()
}

/**
 * Once the JVM has [passedOn] cleared references and the compiler has [rested], dump the heap without another GC. A new
 * collection can leave pending references that look like leaks.
 */
fun held(watched: List<Watched>): List<String> {
    val directory = Files.createTempDirectory("held")
    val dump = directory.resolve("heap.hprof")
    try {
        val diagnostics = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean::class.java)
        ManagementFactory.getMemoryMXBean().gc()
        do {
            dump.deleteIfExists()
            val before = collections()
            passedOn()
            rested()
            diagnostics.dumpHeap(dump.toString(), false)
        } while (collections() != before)
        return FileChannel.open(dump).use { file ->
            Heap(file.map(FileChannel.MapMode.READ_ONLY, 0, file.size())).paths(watched.mapTo(mutableSetOf()) { it.number })
        }
    } finally {
        dump.deleteIfExists()
        directory.deleteIfExists()
    }
}

internal fun compiler(operation: String): String =
    ManagementFactory
        .getPlatformMBeanServer()
        .invoke(ObjectName(DIAGNOSTICS), operation, arrayOf(emptyArray<String>()), arrayOf(Array<String>::class.java.name)) as String

private fun collections(): Long =
    ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionCount }

/**
 * Until the JVM enqueues the references cleared by GC, the first pending reference appears in the dump as a JNI global that
 * keeps its class alive.
 */
private fun passedOn() {
    do {
        val passing = PASSING.invoke(REFERENCES) as Boolean
    } while (passing)
}

/**
 * After dequeuing a method, the compiler holds a JNI global reference to its class loader or to the class itself for a
 * hidden class. A heap dump taken before compilation finishes can mistake that reference for a leak.
 */
private fun rested() {
    if (ManagementFactory.getCompilationMXBean() == null) {
        return
    }
    while (!(unqueued(compiler("compilerQueue")) && resting(compiler("threadPrint")))) {
        Thread.onSpinWait()
    }
}

internal fun unqueued(said: String): Boolean {
    val lines = said.lines()
    val queues = lines.indices.filter { lines[it].endsWith(QUEUE) }
    check(queues.isNotEmpty()) { "no compile queue is named in: $said" }
    return queues.all { lines.getOrNull(it + 1)?.trim() == EMPTY }
}

/**
 * A compiler thread can report no current method while it still releases the previous one. It won't report that it's
 * waiting until then.
 */
internal fun resting(said: String): Boolean {
    val threads = said.split(BLANK).filter { it.startsWith('"') && COMPILER_THREAD in it.lineSequence().first() }
    check(threads.isNotEmpty()) { "no compiler thread is named in: $said" }
    return threads.all { thread -> WAITING in thread.lineSequence().first() && thread.lineSequence().any { it.trim() == UNTASKED } }
}

private class Loaded(
    val at: Int,
    val parent: Long,
    val holders: LongArray,
    val staticNames: LongArray,
    val statics: LongArray,
    val fieldNames: LongArray,
    val fieldTypes: ByteArray
)

private class Heap(
    private val bytes: ByteBuffer
) {
    private val strings = HashMap<Long, Int>()
    private val names = HashMap<Long, Long>()
    private val classes = HashMap<Long, Loaded>()
    private val roots = ArrayList<Pair<Long, String>>()
    private val ids: LongArray
    private val places: IntArray

    init {
        check(bytes.getInt(bytes.header()) == ID_SIZE) { "ids of a heap dump are expected to be $ID_SIZE bytes" }
        var count = 0
        records { tag, at, _ ->
            when (tag) {
                STRING -> strings[bytes.getLong(at)] = at
                LOAD_CLASS -> names[bytes.getLong(at + INT)] = bytes.getLong(at + INT + ID_SIZE + INT)
            }
        }
        objects { _, _ -> count++ }
        ids = LongArray(count)
        var next = 0
        objects { id, _ -> ids[next++] = id }
        ids.sort()
        places = IntArray(count)
        objects { id, at -> places[ids.binarySearch(id)] = at }
    }

    fun paths(numbers: Set<Long>): List<String> {
        val watched = names.entries.firstOrNull { name(it.value) == Watched::class.java.name.replace('.', '/') }?.key ?: return emptyList()
        val wanted = HashMap<Int, Long>()
        ids.indices.forEach { index ->
            val at = places[index]
            if (bytes.get(at) == INSTANCE && bytes.getLong(at + 1 + ID_SIZE + INT) == watched) {
                val number = field(at, "number") { bytes.getLong(it) }
                val referent = field(at, REFERENT) { bytes.getLong(it) }
                val target = ids.binarySearch(referent)
                if (number in numbers && target >= 0) {
                    wanted[target] = number
                }
            }
        }
        val from = IntArray(ids.size) { UNSEEN }
        val kinds = HashMap<Int, String>()
        val ahead = IntArray(ids.size)
        var read = 0
        var written = 0
        roots.forEach { (id, kind) ->
            val index = ids.binarySearch(id)
            if (index >= 0 && from[index] == UNSEEN) {
                from[index] = ROOT
                kinds[index] = kind
                ahead[written++] = index
            }
        }
        while (read < written) {
            val index = ahead[read++]
            references(places[index]) { _, id ->
                val to = ids.binarySearch(id)
                if (to >= 0 && from[to] == UNSEEN) {
                    from[to] = index
                    ahead[written++] = to
                }
            }
        }
        return wanted.entries.filter { from[it.key] != UNSEEN }.sortedBy { it.value }.map { (index, _) -> path(index, from, kinds) }
    }

    private fun path(index: Int, from: IntArray, kinds: Map<Int, String>): String {
        val steps = ArrayList<String>()
        var at = index
        while (from[at] != ROOT) {
            val holder = from[at]
            var through = "?"
            references(places[holder]) { name, id ->
                if (id == ids[at] && through == "?") {
                    through = name()
                }
            }
            steps += through
            at = holder
        }
        steps += "${kinds[at]} ${described(places[at])}"
        return (steps.asReversed() + listOfNotNull(described(places[index]).takeIf { steps.size > 1 })).joinToString(" -> ")
    }

    private fun described(at: Int): String =
        when (bytes.get(at)) {
            CLASS -> "class ${className(bytes.getLong(at + 1))}"
            INSTANCE -> className(bytes.getLong(at + 1 + ID_SIZE + INT))
            else -> className(bytes.getLong(at + 1 + ID_SIZE + INT + INT))
        }

    private fun className(id: Long): String =
        names[id]?.let(::name)?.replace('/', '.') ?: "?"

    private fun name(id: Long): String {
        val at = strings[id] ?: return "?"
        val text = ByteArray(bytes.getInt(at - INT) - ID_SIZE)
        bytes.get(at + ID_SIZE, text)
        return String(text)
    }

    private fun <T> field(at: Int, name: String, read: (Int) -> T): T {
        var place = at + 1 + ID_SIZE + INT + ID_SIZE + INT
        var type = classes[bytes.getLong(at + 1 + ID_SIZE + INT)]
        while (type != null) {
            type.fieldNames.forEachIndexed { index, field ->
                if (name(field) == name) {
                    return read(place)
                }
                place += size(type.fieldTypes[index])
            }
            type = classes[type.parent]
        }
        error("no field $name")
    }

    private inline fun references(at: Int, each: (() -> String, Long) -> Unit) {
        when (bytes.get(at)) {
            CLASS -> {
                val type = classes.getValue(bytes.getLong(at + 1))
                type.holders.forEach { each({ "class ${className(bytes.getLong(at + 1))}" }, it) }
                type.statics.forEachIndexed { index, id ->
                    each({ "class ${className(bytes.getLong(at + 1))}.${name(type.staticNames[index])}" }, id)
                }
            }

            INSTANCE -> {
                val own = bytes.getLong(at + 1 + ID_SIZE + INT)
                each({ className(own) }, own)
                var place = at + 1 + ID_SIZE + INT + ID_SIZE + INT
                var type = classes[own]
                while (type != null) {
                    val reference = type.at == referenceAt
                    type.fieldNames.forEachIndexed { index, field ->
                        val kind = type.fieldTypes[index]
                        if (kind == OBJECT && !(reference && name(field) in UNHELD)) {
                            each({ "${className(own)}.${name(field)}" }, bytes.getLong(place))
                        }
                        place += size(kind)
                    }
                    type = classes[type.parent]
                }
            }

            OBJECTS -> {
                val own = bytes.getLong(at + 1 + ID_SIZE + INT + INT)
                each({ className(own) }, own)
                repeat(bytes.getInt(at + 1 + ID_SIZE + INT)) { index ->
                    each({ "${className(own)}[$index]" }, bytes.getLong(at + 1 + ID_SIZE + INT + INT + ID_SIZE + index * ID_SIZE))
                }
            }
        }
    }

    private val referenceAt: Int by lazy {
        names.entries.first { name(it.value) == "java/lang/ref/Reference" }.key.let { classes.getValue(it).at }
    }

    private inline fun records(each: (Byte, Int, Int) -> Unit) {
        var at = bytes.header() + INT + LONG
        while (at < bytes.limit()) {
            val length = bytes.getInt(at + 1 + INT)
            each(bytes.get(at), at + 1 + INT + INT, length)
            at += 1 + INT + INT + length
        }
    }

    private inline fun objects(each: (Long, Int) -> Unit) {
        val first = classes.isEmpty()
        records { tag, start, length ->
            if (tag == HEAP_DUMP || tag == HEAP_DUMP_SEGMENT) {
                var at = start
                while (at < start + length) {
                    val kind = bytes.get(at)
                    val id = bytes.getLong(at + 1)
                    val rooted = ROOTS[kind]
                    at +=
                        when {
                            rooted != null -> {
                                if (first) {
                                    roots += id to rooted.first
                                }
                                1 + ID_SIZE + rooted.second
                            }

                            kind == CLASS -> {
                                each(id, at)
                                loaded(at, id, first)
                            }

                            kind == INSTANCE -> {
                                each(id, at)
                                1 + ID_SIZE + INT + ID_SIZE + INT + bytes.getInt(at + 1 + ID_SIZE + INT + ID_SIZE)
                            }

                            kind == OBJECTS -> {
                                each(id, at)
                                1 + ID_SIZE + INT + INT + ID_SIZE + bytes.getInt(at + 1 + ID_SIZE + INT) * ID_SIZE
                            }

                            kind == PRIMITIVES -> {
                                val element = size(bytes.get(at + 1 + ID_SIZE + INT + INT))
                                1 + ID_SIZE + INT + INT + 1 + bytes.getInt(at + 1 + ID_SIZE + INT) * element
                            }

                            else -> error("unknown heap dump record $kind at $at")
                        }
                }
            }
        }
    }

    private fun loaded(at: Int, id: Long, noted: Boolean): Int {
        val fixed = at + 1 + ID_SIZE + INT
        var place = fixed + CLASS_IDS * ID_SIZE + INT
        val constants = bytes.getShort(place).toInt() and SHORT_MASK
        place += SHORT
        repeat(constants) {
            place += SHORT + 1 + size(bytes.get(place + SHORT))
        }
        val staticNames = ArrayList<Long>()
        val statics = ArrayList<Long>()
        val staticCount = bytes.getShort(place).toInt() and SHORT_MASK
        place += SHORT
        repeat(staticCount) {
            val type = bytes.get(place + ID_SIZE)
            if (type == OBJECT) {
                staticNames += bytes.getLong(place)
                statics += bytes.getLong(place + ID_SIZE + 1)
            }
            place += ID_SIZE + 1 + size(type)
        }
        val fields = bytes.getShort(place).toInt() and SHORT_MASK
        place += SHORT
        if (noted) {
            classes[id] =
                Loaded(
                    at,
                    bytes.getLong(fixed),
                    LongArray(HOLDERS) { bytes.getLong(fixed + it * ID_SIZE) },
                    staticNames.toLongArray(),
                    statics.toLongArray(),
                    LongArray(fields) { bytes.getLong(place + it * (ID_SIZE + 1)) },
                    ByteArray(fields) { bytes.get(place + it * (ID_SIZE + 1) + ID_SIZE) },
                )
        }
        return place + fields * (ID_SIZE + 1) - at
    }

    private fun size(type: Byte): Int =
        when (type.toInt()) {
            BOOLEAN, BYTE -> 1
            CHAR, SHORT_TYPE -> SHORT
            FLOAT, INT_TYPE -> INT
            else -> LONG
        }
}

private fun ByteBuffer.header(): Int =
    (0 until limit()).first { get(it) == 0.toByte() } + 1

private const val DIAGNOSTICS = "com.sun.management:type=DiagnosticCommand"
private val REFERENCES: Any = Class.forName("jdk.internal.access.SharedSecrets").getMethod("getJavaLangRefAccess").invoke(null)
private val PASSING = Class.forName("jdk.internal.access.JavaLangRefAccess").getMethod("waitForReferenceProcessing")
private const val QUEUE = "compile queue:"
private const val EMPTY = "Empty"
private const val COMPILER_THREAD = "CompilerThread"
private const val WAITING = "waiting on condition"
private const val UNTASKED = "No compile task"
private val BLANK = Regex("""\n\s*\n""")
private const val ID_SIZE = 8
private const val INT = 4
private const val LONG = 8
private const val SHORT = 2
private const val SHORT_MASK = 0xFFFF
private const val UNSEEN = -1
private const val ROOT = -2
private const val STRING: Byte = 0x01
private const val LOAD_CLASS: Byte = 0x02
private const val HEAP_DUMP: Byte = 0x0C
private const val HEAP_DUMP_SEGMENT: Byte = 0x1C
private const val CLASS: Byte = 0x20
private const val INSTANCE: Byte = 0x21
private const val OBJECTS: Byte = 0x22
private const val PRIMITIVES: Byte = 0x23
private const val OBJECT: Byte = 2
private const val BOOLEAN = 4
private const val CHAR = 5
private const val FLOAT = 6
private const val BYTE = 8
private const val SHORT_TYPE = 9
private const val INT_TYPE = 10

private const val CLASS_IDS = 6

private const val HOLDERS = 4
private const val REFERENT = "referent"

private val UNHELD = setOf(REFERENT, "discovered")

private val ROOTS: Map<Byte, Pair<String, Int>> =
    mapOf(
        0xFF.toByte() to ("unknown root" to 0),
        0x01.toByte() to ("JNI global" to ID_SIZE),
        0x02.toByte() to ("JNI local" to INT + INT),
        0x03.toByte() to ("stack of a thread" to INT + INT),
        0x04.toByte() to ("native stack" to INT),
        0x05.toByte() to ("system class" to 0),
        0x06.toByte() to ("thread block" to INT),
        0x07.toByte() to ("monitor" to 0),
        0x08.toByte() to ("thread" to INT + INT),
    )
