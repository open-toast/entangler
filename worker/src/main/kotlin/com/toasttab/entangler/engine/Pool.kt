package com.toasttab.entangler.engine

import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal const val URGENT = 0

internal const val SPECULATIVE = 2

internal class Pool(name: String, threads: Int, private val onError: (String, Throwable) -> Unit) {
    class Job(var priority: Int, val order: Long, val lane: String?, val body: () -> Unit)

    private val lock = ReentrantLock()
    private val waiting = ArrayList<Job>()
    private val busy = HashSet<String>()
    private val resting = ArrayDeque<Condition>()
    private var woken = 0
    private var submitted = 0L

    init {
        repeat(threads) { index ->
            val parked = lock.newCondition()
            Thread.ofPlatform().name("$name-${index + 1}").daemon(true).start { serve(parked) }
        }
    }

    fun submit(priority: Int, lane: String?, body: () -> Unit): Job =
        lock.withLock {
            val job = Job(priority, submitted++, lane, body)
            waiting += job
            wakeIfNeeded()
            job
        }

    fun promote(job: Job, priority: Int) {
        lock.withLock {
            if (priority < job.priority) {
                job.priority = priority
            }
        }
    }

    fun backlog(): Int =
        lock.withLock { waiting.size }

    fun idle(): Int =
        lock.withLock { resting.size }

    private fun serve(parked: Condition) {
        while (true) {
            val job = take(parked)
            try {
                job.body()
            } catch (failure: Throwable) {
                onError("pool job", failure)
            } finally {
                release(job)
            }
        }
    }

    private fun take(parked: Condition): Job =
        lock.withLock {
            var job = next()
            while (job == null) {
                resting.addLast(parked)
                try {
                    parked.await()
                } finally {
                    if (!resting.remove(parked)) {
                        woken--
                    }
                }
                job = next()
            }
            waiting.remove(job)
            job.lane?.let(busy::add)
            wakeIfNeeded()
            job
        }

    private fun wakeIfNeeded() {
        if (startable() > woken) {
            resting.removeLastOrNull()?.let {
                woken++
                it.signal()
            }
        }
    }

    private fun startable(): Int {
        var count = 0
        var lanes: HashSet<String>? = null
        for (job in waiting) {
            val lane = job.lane
            if (lane == null) {
                count++
            } else if (lane !in busy && (lanes ?: HashSet<String>().also { lanes = it }).add(lane)) {
                count++
            }
        }
        return count
    }

    private fun next(): Job? {
        var best: Job? = null
        for (job in waiting) {
            if ((job.lane == null || job.lane !in busy) && (best == null || URGENCY.compare(job, best) < 0)) {
                best = job
            }
        }
        return best
    }

    private fun release(job: Job) {
        val lane = job.lane ?: return
        lock.withLock {
            busy.remove(lane)
            wakeIfNeeded()
        }
    }
}

private val URGENCY = compareBy<Pool.Job>({ it.priority }, { it.order })
