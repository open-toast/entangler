package com.toasttab.entangler

import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.Setup
import org.openjdk.jmh.annotations.State
import org.openjdk.jmh.annotations.Threads
import java.time.Duration
import java.util.concurrent.ThreadLocalRandom

private const val KEYS = 1_024
private const val SESSIONS = 10
private val MINUTE = Duration.ofMinutes(1)

@State(Scope.Benchmark)
class FreshBenchmark {
    private val fresh = Fresh<String, String>(MINUTE)
    private val keys = List(KEYS) { "module-$it/src/main/kotlin" }
    private var next = 0

    @Setup
    fun fill() {
        keys.forEach { key -> fresh.get(key) { it } }
    }

    @Benchmark
    fun hit(): String =
        fresh.get(keys[next++ % KEYS]) { it }

    @Benchmark
    @Threads(SESSIONS)
    fun hitTenThreads(): String =
        fresh.get(keys[ThreadLocalRandom.current().nextInt(KEYS)]) { it }
}
