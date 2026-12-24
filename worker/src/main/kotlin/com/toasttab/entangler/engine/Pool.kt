package com.toasttab.entangler.engine

import java.util.PriorityQueue
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal const val URGENT = 0

internal const val SPECULATIVE = 2

internal class Pool(name: String, private val threads: Int, private val onError: (String, Throwable) -> Unit) {
    inner class Job(var priority: Int, private val order: Long, val lane: String?, private val body: () -> Unit) : Runnable, Comparable<Job> {
        override fun run() {
            try {
                body()
            } catch (failure: Throwable) {
                onError("pool job", failure)
            } finally {
                lane?.let(::finished)
            }
        }

        override fun compareTo(other: Job): Int =
            compareValuesBy(this, other, { it.priority }, { it.order })
    }

    private class Lane(var inExecutor: Job) {
        val behind = PriorityQueue<Job>()
    }

    private val executor =
        ThreadPoolExecutor(threads, threads, 0, TimeUnit.SECONDS, PriorityBlockingQueue(), Thread.ofPlatform().name("$name-", 1).daemon(true).factory())
    private val lanes = HashMap<String, Lane>()
    private var submitted = 0L

    init {
        executor.prestartAllCoreThreads()
    }

    fun submit(priority: Int, lane: String?, body: () -> Unit): Job =
        synchronized(lanes) {
            val job = Job(priority, submitted++, lane, body)
            val busy = lane?.let(lanes::get)
            if (busy != null) {
                busy.behind += job
                overtake(busy)
            } else {
                lane?.let { lanes[it] = Lane(job) }
                executor.execute(job)
            }
            job
        }

    fun promote(job: Job, priority: Int) {
        synchronized(lanes) {
            if (priority >= job.priority) {
                return
            }
            val lane = job.lane?.let(lanes::get)
            if (lane != null && lane.behind.remove(job)) {
                job.priority = priority
                lane.behind += job
                overtake(lane)
            } else if (executor.remove(job)) {
                job.priority = priority
                executor.execute(job)
            }
        }
    }

    fun backlog(): Int =
        synchronized(lanes) { executor.queue.size + lanes.values.sumOf { it.behind.size } }

    fun idle(): Int =
        threads - executor.activeCount

    private fun overtake(lane: Lane) {
        val first = lane.behind.peek() ?: return
        val waiting = lane.inExecutor
        if (first < waiting && executor.remove(waiting)) {
            lane.behind.remove(first)
            lane.behind += waiting
            lane.inExecutor = first
            executor.execute(first)
        }
    }

    private fun finished(name: String) {
        synchronized(lanes) {
            val lane = lanes.getValue(name)
            val next = lane.behind.poll()
            if (next == null) {
                lanes.remove(name)
            } else {
                lane.inExecutor = next
                executor.execute(next)
            }
        }
    }
}
