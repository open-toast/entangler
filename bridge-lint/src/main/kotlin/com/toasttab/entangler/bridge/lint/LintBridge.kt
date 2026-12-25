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
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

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
class LintBridge :
    Bridge,
    AutoCloseable {
    private val seats =
        Places<Seat>(System::nanoTime) { seat ->
            seat.environment?.dispose()
            seat.environment = null
        }

    init {
        EventThread.retire()
    }

    override fun apply(request: Request): Reply =
        when (request["command"]) {
            "trim" -> mapOf("closed" to seats.trim(request["idleMillis"] as Long, request["keep"] as Int))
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
