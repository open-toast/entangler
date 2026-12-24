package com.toasttab.entangler

import com.toasttab.entangler.engine.Analysis
import com.toasttab.entangler.engine.Finding
import com.toasttab.entangler.engine.Outcome
import com.toasttab.entangler.engine.ResultCache
import com.toasttab.entangler.engine.ResultStore
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.Setup
import org.openjdk.jmh.annotations.State
import org.openjdk.jmh.annotations.TearDown
import org.openjdk.jmh.annotations.Threads
import java.nio.file.Files
import java.util.concurrent.ThreadLocalRandom

private const val KEYS = 4_096
private const val BATCH = 16
private const val DAY_MILLIS = 86_400_000L
private const val ROW_LIMIT = 1_000_000
private const val SESSIONS = 10

private val RESULT =
    Analysis(
        Outcome.OK,
        listOf(
            Finding("detekt", "MagicNumber", "This expression contains a magic number. Consider defining it to a well named constant.", 41, 17),
            Finding("lint", "ExampleLogging", "Use the project's logger factory to create a logger.", 12, 5),
        ),
        null,
        41_250,
        false,
    )

@State(Scope.Benchmark)
class ResultStoreBenchmark {
    private val directory = Files.createTempDirectory("results")
    private val store = ResultStore.open(directory, DAY_MILLIS, ROW_LIMIT, System::currentTimeMillis)
    private val present = List(KEYS) { sha256("present $it") }
    private val absent = List(KEYS) { sha256("absent $it") }
    private var next = 0

    @Setup
    fun fill() {
        store.write(present.map { it to RESULT }, emptyList())
    }

    @TearDown
    fun close() {
        store.close()
        directory.toFile().deleteRecursively()
    }

    @Benchmark
    fun readPresent(): Any? =
        store.read(present[next++ % KEYS])

    @Benchmark
    fun readAbsent(): Any? =
        store.read(absent[next++ % KEYS])

    @Benchmark
    fun writeSixteen() {
        store.write(List(BATCH) { present[next++ % KEYS] to RESULT }, emptyList())
    }
}

@State(Scope.Benchmark)
class ResultCacheBenchmark {
    private val directory = Files.createTempDirectory("results")
    private val cache = ResultCache(ResultStore.open(directory, DAY_MILLIS, ROW_LIMIT, System::currentTimeMillis), KEYS) { _, _ -> }
    private val present = List(KEYS) { sha256("present $it") }
    private val absent = List(KEYS) { sha256("absent $it") }
    private var next = 0

    @Setup
    fun fill() {
        present.forEach { cache.finish(it, RESULT) }
    }

    @TearDown
    fun close() {
        cache.close()
        directory.toFile().deleteRecursively()
    }

    @Benchmark
    fun hitInMemory(): Any? =
        cache.known(present[next++ % KEYS])

    @Benchmark
    fun miss(): Any? =
        absent[next++ % KEYS].let { cache.known(it) ?: cache.stored(it) }

    @Benchmark
    @Threads(SESSIONS)
    fun hitInMemoryTenThreads(): Any? =
        cache.known(present[ThreadLocalRandom.current().nextInt(KEYS)])
}
