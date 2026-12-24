package com.toasttab.entangler.engine

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal const val URGENT = 0

internal const val SPECULATIVE = 2

private const val BACKLOG_LIMIT = 24

internal class Scheduler(
    private val analyzers: List<Analyzer>,
    private val cache: ResultCache,
    private val buildStamp: String,
    private val onError: (String, Throwable) -> Unit,
) {
    private class Job(val priority: Int, val order: Long, val started: AtomicBoolean, val body: () -> Unit) : Comparable<Job> {
        override fun compareTo(other: Job): Int =
            compareValuesBy(this, other, Job::priority, Job::order)
    }

    private class Flight(val future: CompletableFuture<Analysis>, val started: AtomicBoolean, val body: () -> Unit)

    private val order = AtomicLong()
    private val inFlight = ConcurrentHashMap<String, Flight>()
    private val lanes =
        analyzers.associate { analyzer ->
            val queue = PriorityBlockingQueue<Job>()
            Thread.ofPlatform().name("lane-${analyzer.id}").daemon(true).start {
                while (true) {
                    val job = queue.take()
                    if (job.started.compareAndSet(false, true)) {
                        job.body()
                    }
                }
            }
            analyzer.id to queue
        }

    val ids: List<String> = analyzers.map { it.id }

    fun submit(target: Target, priority: Int): Map<String, CompletableFuture<Analysis>> =
        analyzers.mapNotNull { analyzer -> submit(analyzer, target, priority)?.let { analyzer.id to it } }.toMap()

    private fun submit(analyzer: Analyzer, target: Target, priority: Int): CompletableFuture<Analysis>? {
        val plan =
            try {
                analyzer.plan(target)
            } catch (failure: Exception) {
                onError("${analyzer.id} plan", failure)
                Plan.Skip("plan failed: ${failure.message}")
            }
        return when (plan) {
            Plan.NotApplicable -> null
            is Plan.Skip -> CompletableFuture.completedFuture(Analysis(Outcome.SKIPPED, emptyList(), plan.reason, 0, false))
            is Plan.Run -> run(analyzer, target, plan, priority)
        }
    }

    private fun run(analyzer: Analyzer, target: Target, plan: Plan.Run, priority: Int): CompletableFuture<Analysis> {
        val key = sha256("$buildStamp|${analyzer.id}|${plan.fingerprint}|${target.relPath}|${target.hash}")
        cache.get(key)?.let { return CompletableFuture.completedFuture(it) }
        val queue = lanes.getValue(analyzer.id)
        val created = AtomicBoolean()
        val flight =
            inFlight.computeIfAbsent(key) {
                created.set(true)
                val future = CompletableFuture<Analysis>()
                Flight(future, AtomicBoolean()) {
                    val analysis =
                        try {
                            plan.body()
                        } catch (failure: Throwable) {
                            onError(analyzer.id, failure)
                            Analysis(Outcome.FAILED, emptyList(), failure.toString().take(300), 0, false)
                        }
                    try {
                        cache.put(key, analysis)
                    } catch (failure: Exception) {
                        onError("cache", failure)
                    }
                    inFlight.remove(key)
                    future.complete(analysis)
                }
            }
        if (created.get() && priority >= SPECULATIVE && queue.size > BACKLOG_LIMIT) {
            inFlight.remove(key, flight)
            return CompletableFuture.completedFuture(Analysis(Outcome.SKIPPED, emptyList(), "backlog", 0, false))
        }
        queue.add(Job(priority, order.incrementAndGet(), flight.started, flight.body))
        return flight.future
    }
}
