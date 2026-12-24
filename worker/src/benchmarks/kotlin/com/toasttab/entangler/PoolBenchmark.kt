package com.toasttab.entangler

import com.toasttab.entangler.engine.Pool
import com.toasttab.entangler.engine.URGENT
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.State
import org.openjdk.jmh.annotations.Threads
import java.util.concurrent.CompletableFuture

private const val THREADS = 24
private const val SESSIONS = 10

@State(Scope.Benchmark)
class PoolBenchmark {
    private val pool = Pool("bench", THREADS) { _, _ -> }

    @Benchmark
    fun oneJob(): Int =
        submit(null).get()

    @Benchmark
    fun oneCheck(): Int =
        listOf(submit("lint"), submit("detekt"), submit(null), submit(null)).sumOf { it.get() }

    @Benchmark
    @Threads(SESSIONS)
    fun oneCheckTenThreads(): Int =
        listOf(submit("lint"), submit("detekt"), submit(null), submit(null)).sumOf { it.get() }

    private fun submit(lane: String?): CompletableFuture<Int> {
        val done = CompletableFuture<Int>()
        pool.submit(URGENT, lane) { done.complete(1) }
        return done
    }
}
