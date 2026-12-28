package com.toasttab.entangler.bridge.lint

import com.android.ide.common.resources.ResourceRepository
import com.android.tools.lint.PooledMain
import com.android.tools.lint.UastEnvironment
import com.android.tools.lint.checks.DesugaredMethodLookup
import com.toasttab.entangler.bridge.EventThread
import com.toasttab.entangler.bridge.Place
import com.toasttab.entangler.bridge.Places
import com.toasttab.entangler.bridge.protocol.LintProtocol
import com.toasttab.entangler.bridge.protocol.LintReply
import com.toasttab.entangler.bridge.protocol.LintRequest
import java.io.File
import java.nio.file.Path
import java.time.Duration
import java.time.InstantSource
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A bridge to lint's command-line interface for checking one Kotlin file at a time per compiler environment. It reuses the
 * environment for each classpath across requests. Requests for different environments can run concurrently.
 */
class LintBridge :
    LintProtocol,
    AutoCloseable {
    private val seats = Places(InstantSource.system(), Seat::dispose)

    init {
        EventThread.retire()
    }

    override fun trim(idle: Duration): Int =
        seats.trim(idle)

    override fun release(environments: List<String>): Int =
        seats.release(environments)

    override fun count(): Int =
        seats.all().count { it.environment != null }

    override fun close() {
        seats.close()
        UastEnvironment.disposeApplicationEnvironment()
    }

    override fun analyze(request: LintRequest): LintReply {
        val seat = seats.enter(request.environment) { Seat(request.environment) }
        try {
            return seat.turn.withLock {
                val beside = request.beside.associate { Path.of(it.path) to it.content }
                val main =
                    PooledMain(
                        seat,
                        File(request.empty),
                        File(request.path),
                        request.content,
                        beside,
                        request.checkTestSources,
                        request.everyResource,
                        request.mergedManifest,
                        Surroundings(request.sourceSet, request.resources.map(::File), request.resourcesStamp, request.backported.map(::File)),
                    )
                val exit = main.run(request.args.toTypedArray())
                check(main.served) { "lint did not analyze the in-memory content" }
                LintReply(exit, main.reused, main.readManifest, main.gathered.toList(), main.leftOut)
            }
        } finally {
            seats.leave(seat, request.limit)
        }
    }
}

/** A slot for a compiler environment that only one run can use at a time. */
class Seat internal constructor(
    key: String
) : Place(key) {
    internal val turn = ReentrantLock(true)

    /** The compiler environment from a previous run, or null before the first run builds one and after a failed run. */
    @Volatile
    var environment: UastEnvironment? = null

    @Volatile
    internal var resources: Pair<String, ResourceRepository>? = null

    @Volatile
    internal var backported: Pair<List<File>, DesugaredMethodLookup>? = null

    /** Disposes of the compiler environment if a run left one behind. */
    fun dispose() {
        environment?.dispose()
        environment = null
        resources = null
        backported = null
    }
}

/**
 * Lint inputs the build supplies for a Kotlin file in addition to its classpath.
 *
 * @property sourceSet lint's name for the source set, or an empty string if there's no Kotlin file
 * @property resources directories where lint looks for the module's resources
 * @property resourcesStamp identifier for the contents of [resources]
 * @property backported files listing what the build desugars when core library desugaring is enabled
 */
class Surroundings(
    val sourceSet: String,
    val resources: List<File>,
    val resourcesStamp: String,
    val backported: List<File>,
)
