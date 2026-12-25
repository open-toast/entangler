package com.toasttab.entangler.engine

import com.github.benmanes.caffeine.cache.Caffeine
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal class ResultCache(
    private val store: ResultStore?,
    memoryLimit: Int,
    private val onError: (String, Throwable) -> Unit
) : AutoCloseable {
    private class Change(
        val key: String,
        val analysis: Analysis?
    )

    private val memory = Caffeine.newBuilder().maximumSize(
        memoryLimit.toLong()
    ).executor(Runnable::run).recordStats().buildAsync<String, Analysis>()
    private val changes = LinkedBlockingQueue<Change>(QUEUE_LIMIT)
    private val failures = AtomicInteger()

    @Volatile
    private var persisting = store != null

    @Volatile
    private var closed = false

    private val writer = store?.let { Thread.ofPlatform().name("result-store").daemon(true).start { write(it) } }

    fun known(key: String): CompletableFuture<Analysis>? =
        memory.getIfPresent(key)

    fun stored(key: String): Analysis? {
        val stored = read(key) ?: return null
        changes.offer(Change(key, null))
        memory.put(key, CompletableFuture.completedFuture(stored))
        return stored
    }

    fun begin(key: String, start: () -> CompletableFuture<Analysis>): CompletableFuture<Analysis> =
        memory.get(key) { _, _ -> start() }

    fun finish(key: String, analysis: Analysis) {
        if (analysis.outcome == Outcome.FAILED) {
            memory.synchronous().invalidate(key)
            return
        }
        val stored = analysis.asCached()
        memory.put(key, CompletableFuture.completedFuture(stored))
        if (persisting) {
            changes.offer(Change(key, stored))
        }
    }

    fun inMemory(): String {
        val results = memory.synchronous()
        results.cleanUp()
        return "${results.estimatedSize()} results in memory (${results.stats().evictionCount()} evicted)"
    }

    fun rows(): Long {
        if (store == null || !persisting) {
            return -1
        }
        return try {
            store.rows()
        } catch (failure: Exception) {
            failed("result store count", failure)
            -1
        }
    }

    override fun close() {
        closed = true
        writer?.join(CLOSE_WAIT_MILLIS)
        store?.close()
    }

    private fun read(key: String): Analysis? {
        if (store == null || !persisting) {
            return null
        }
        return try {
            store.read(key).also { succeeded() }
        } catch (failure: Exception) {
            failed("result store read", failure)
            null
        }
    }

    private fun write(store: ResultStore) {
        var purgedAt = 0L
        while (persisting && (!closed || changes.isNotEmpty())) {
            val first = changes.poll(POLL_MILLIS, TimeUnit.MILLISECONDS)
            try {
                if (first != null) {
                    val batch = mutableListOf(first)
                    changes.drainTo(batch, BATCH_LIMIT)
                    store.write(
                        batch.mapNotNull { change ->
                            change.analysis?.let { change.key to it }
                        },
                        batch.filter { it.analysis == null }.map { it.key }
                    )
                }
                if (System.currentTimeMillis() - purgedAt > PURGE_INTERVAL_MILLIS) {
                    purgedAt = System.currentTimeMillis()
                    store.purge()
                }
                succeeded()
            } catch (failure: Exception) {
                failed("result store write", failure)
            }
        }
    }

    private fun succeeded() {
        if (failures.get() != 0) {
            failures.set(0)
        }
    }

    private fun failed(what: String, failure: Exception) {
        onError(what, failure)
        if (failures.incrementAndGet() >= FAILURE_LIMIT) {
            persisting = false
            changes.clear()
        }
    }
}

private const val BATCH_LIMIT = 512
private const val QUEUE_LIMIT = 10_000
private const val POLL_MILLIS = 200L
private const val CLOSE_WAIT_MILLIS = 2_000L
private const val PURGE_INTERVAL_MILLIS = 3_600_000L
private const val FAILURE_LIMIT = 5
