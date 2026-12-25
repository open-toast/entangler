package com.toasttab.entangler.bridge.lint

import com.android.tools.lint.PooledMain
import com.android.tools.lint.UastEnvironment
import com.toasttab.entangler.bridge.Bridge
import com.toasttab.entangler.bridge.EventThread
import com.toasttab.entangler.bridge.Place
import com.toasttab.entangler.bridge.Places
import com.toasttab.entangler.bridge.Reply
import com.toasttab.entangler.bridge.Request
import java.io.File
import java.time.Duration
import java.time.InstantSource
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A bridge to lint's command-line interface for checking one Kotlin file at a time per compiler environment. It reuses the
 * environment for each classpath across requests. Requests for different environments can run concurrently.
 *
 * Pass lint's command line in `args`, a key identifying all compiler environment inputs in `environment`, and the number of
 * environments to retain in `limit`. Supply an existing empty directory in `empty`, the file path as listed in the lint project
 * in `path`, and the file contents in `content`.
 *
 * The reply gives lint's exit code in `exit` and indicates whether a previous run built the environment in `reused`. Use the
 * reply only if `served` confirms that lint analyzed the in-memory content.
 *
 * Set `command` to `trim` to close environments unused for `idle`, then close the least recently used ones until at most `keep`
 * remain. Set it to `count` to get the number of live environments.
 */
class LintBridge :
    Bridge,
    AutoCloseable {
    private val seats =
        Places<Seat>(InstantSource.system()) { seat ->
            seat.environment?.dispose()
            seat.environment = null
        }

    init {
        EventThread.retire()
    }

    override fun apply(request: Request): Reply =
        when (request["command"]) {
            "trim" -> mapOf("closed" to seats.trim(request["idle"] as Duration, request["keep"] as Int))
            "count" -> mapOf("count" to seats.all().count { it.environment != null })
            else -> analyze(request)
        }

    override fun close() {
        seats.close()
        UastEnvironment.disposeApplicationEnvironment()
    }

    private fun analyze(request: Request): Reply {
        val seat = seats.enter(request["environment"] as String) { Seat(request["environment"] as String) }
        try {
            return seat.turn.withLock {
                val main = PooledMain(seat, File(request["empty"] as String), File(request["path"] as String), request["content"] as String)
                val exit = main.run((request["args"] as List<*>).map { it as String }.toTypedArray())
                mapOf("exit" to exit, "reused" to main.reused, "served" to main.served)
            }
        } finally {
            seats.leave(seat, request["limit"] as Int)
        }
    }
}

/** A slot for a compiler environment that only one run can use at a time. */
class Seat internal constructor(
    key: String
) : Place(key) {
    internal val turn = ReentrantLock()

    /** The compiler environment from a previous run, or null before the first run builds one and after a failed run. */
    @Volatile
    var environment: UastEnvironment? = null
}
