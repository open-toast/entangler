package com.toasttab.entangler.engine

import java.util.concurrent.atomic.AtomicInteger

internal class Breaker(
    private val limit: Int,
    private val restMillis: Long
) {
    private val failures = AtomicInteger()

    @Volatile
    private var trippedAt = 0L

    fun allows(): Boolean {
        if (failures.get() < limit) {
            return true
        }
        if (System.currentTimeMillis() - trippedAt < restMillis) {
            return false
        }
        failures.set(limit - 1)
        return true
    }

    fun succeeded() {
        failures.set(0)
    }

    fun failed() {
        if (failures.incrementAndGet() >= limit) {
            trippedAt = System.currentTimeMillis()
        }
    }
}
