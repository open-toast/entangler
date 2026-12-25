package com.toasttab.entangler.engine

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal class Pool(
    private val threads: Int,
    private val executor: ExecutorService,
    private val onError: (String, Throwable) -> Unit
) {
    private class Job(
        val order: Long,
        val lane: String?,
        val body: () -> Unit
    )

    constructor(name: String, threads: Int, onError: (String, Throwable) -> Unit) :
        this(threads, Executors.newFixedThreadPool(threads, Thread.ofPlatform().name("$name-", 1).daemon(true).factory()), onError)

    private val lock = ReentrantLock()
    private val running = mutableMapOf<Any, ArrayDeque<Job>>()
    private val startable = mutableMapOf<Any, ArrayDeque<Job>>()
    private var waiting = 0
    private var submitted = 0L

    fun submit(lane: String?, body: () -> Unit) {
        lock.withLock {
            val job = Job(submitted++, lane, body)
            val behind = running[job.slot()]
            (behind ?: startable.getOrPut(job.slot()) { ArrayDeque() }) += job
            waiting++
            if (behind == null) {
                startNext()
            }
        }
    }

    fun backlog(): Int =
        lock.withLock { waiting }

    fun idle(): Int =
        lock.withLock { threads - running.size }

    private fun startNext() {
        if (running.size >= threads) {
            return
        }
        val (slot, queue) = startable.entries.minByOrNull { it.value.first().order } ?: return
        startable.remove(slot)
        running[slot] = queue
        val job = queue.removeFirst()
        waiting--
        executor.execute {
            try {
                job.body()
            } catch (failure: Throwable) {
                onError("pool job", failure)
            } finally {
                ended(slot)
            }
        }
    }

    private fun ended(slot: Any) {
        lock.withLock {
            running.remove(slot)?.takeIf { it.isNotEmpty() }?.let { startable[slot] = it }
            startNext()
        }
    }

    private fun Job.slot(): Any =
        lane ?: this
}
