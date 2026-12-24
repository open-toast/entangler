package com.toasttab.entangler.bridge.lint

import com.android.tools.lint.PooledMain
import com.android.tools.lint.UastEnvironment
import com.toasttab.entangler.bridge.EventThread
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import java.util.function.Function

/**
 * A bridge to lint's command-line entry point for a single Kotlin file. It caches the compiler environment for the file's
 * classpath between requests. Requests for the same environment run one at a time. Requests for different environments can run
 * concurrently.
 *
 * Pass the lint arguments in `args`, a key identifying all compiler environment inputs in `environment`, the maximum number of
 * cached environments in `limit` and an existing empty directory in `empty`. Use the path listed in the lint project for `path`
 * and the file's in-memory text for `content`.
 *
 * The reply contains lint's exit code in `exit`. The `reused` flag indicates whether the environment came from an earlier run.
 * Discard the reply unless `served` is true, since lint may have skipped the in-memory content.
 *
 * Set `command` to `trim` to close environments idle for `idleMillis` milliseconds, then close the least recently used ones until
 * at most `keep` remain. Set it to `count` to get the number of live environments.
 */
class LintBridge : Function<Map<String, Any?>, Map<String, Any?>>, AutoCloseable {
    private val environments = Environments()

    init {
        EventThread.retire()
    }

    override fun apply(request: Map<String, Any?>): Map<String, Any?> =
        when (request["command"]) {
            "trim" -> mapOf("closed" to environments.trim(request["idleMillis"] as Long, request["keep"] as Int))
            "count" -> mapOf("count" to environments.count())
            else -> analyze(request)
        }

    override fun close() {
        environments.close()
        UastEnvironment.disposeApplicationEnvironment()
    }

    private fun analyze(request: Map<String, Any?>): Map<String, Any?> {
        val seat = environments.enter(request["environment"] as String)
        try {
            val main = PooledMain(seat, File(request["empty"] as String), File(request["path"] as String), request["content"] as String)
            val exit = main.run((request["args"] as List<*>).map { it as String }.toTypedArray())
            return mapOf("exit" to exit, "reused" to main.reused, "served" to main.served)
        } finally {
            environments.leave(seat, request["limit"] as Int)
        }
    }
}

/** A slot for a compiler environment that only one run can use at a time. */
class Seat internal constructor(internal val key: String) {
    internal val turn = ReentrantLock()
    internal var users = 0
    internal var usedAt = 0L

    /** The compiler environment from a previous run, or null before the first run builds one and after a failed run. */
    var environment: UastEnvironment? = null
}

/** A cache of compiler environments shared across lint runs, ordered from least to most recently used. */
class Environments : AutoCloseable {
    private val pooling = ReentrantLock()
    private val seats = mutableMapOf<String, Seat>()

    /** Waits for exclusive access to the environment named [key] and returns its seat. */
    fun enter(key: String): Seat {
        val seat =
            pooling.withLock {
                seats.getOrPut(key) { Seat(key) }.also { it.users++ }
            }
        seat.turn.lock()
        return seat
    }

    /**
     * Releases the seat. If the pool exceeds [limit], disposes of idle environments in order of
     * least recent use until the pool meets the limit or none are idle.
     */
    fun leave(seat: Seat, limit: Int) {
        seat.turn.unlock()
        val closing =
            pooling.withLock {
                seat.users--
                seat.usedAt = System.nanoTime()
                val evicted = seats.values.filter { it.users == 0 }.sortedBy { it.usedAt }.take((seats.size - limit).coerceAtLeast(0))
                evicted.forEach { seats.remove(it.key) }
                evicted
            }
        closing.forEach(::dispose)
    }

    fun trim(idleMillis: Long, keep: Int): Int {
        val closing =
            pooling.withLock {
                val now = System.nanoTime()
                val idle = seats.values.filter { it.users == 0 }.sortedBy { it.usedAt }
                val expired = idle.filter { now - it.usedAt > idleMillis * 1_000_000 }
                val chosen = expired + (idle - expired.toSet()).take((seats.size - expired.size - keep).coerceAtLeast(0))
                chosen.forEach { seats.remove(it.key) }
                chosen
            }
        closing.forEach(::dispose)
        return closing.size
    }

    fun count(): Int =
        pooling.withLock { seats.values.count { it.environment != null } }

    override fun close() {
        val all =
            pooling.withLock {
                seats.values.toList().also { seats.clear() }
            }
        all.forEach(::dispose)
    }

    private fun dispose(seat: Seat) {
        seat.environment?.dispose()
        seat.environment = null
    }
}
