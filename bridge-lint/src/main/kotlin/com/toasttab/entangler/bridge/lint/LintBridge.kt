package com.toasttab.entangler.bridge.lint

import com.android.tools.lint.PooledMain
import com.android.tools.lint.UastEnvironment
import java.io.File
import java.util.function.Function

/**
 * A bridge to lint's command-line entry point for a single Kotlin file. It caches the compiler environment for the file's
 * classpath between requests.
 *
 * Pass the lint arguments in `args`, a key identifying all compiler environment inputs in `environment`, the maximum number of
 * cached environments in `limit` and an existing empty directory in `empty`. Use the path listed in the lint project for `path`
 * and the file's in-memory text for `content`.
 *
 * The reply contains lint's exit code in `exit`. The `reused` flag indicates whether the environment came from an earlier run.
 * Discard the reply unless `served` is true, since lint may have skipped the in-memory content.
 */
class LintBridge : Function<Map<String, Any?>, Map<String, Any?>>, AutoCloseable {
    private val environments = Environments()

    @Synchronized
    override fun apply(request: Map<String, Any?>): Map<String, Any?> {
        val main =
            PooledMain(
                environments = environments,
                key = request["environment"] as String,
                limit = request["limit"] as Int,
                emptyDirectory = File(request["empty"] as String),
                file = File(request["path"] as String),
                content = request["content"] as String,
            )
        val exit = main.run((request["args"] as List<*>).map { it as String }.toTypedArray())
        return mapOf("exit" to exit, "reused" to main.reused, "served" to main.served)
    }

    @Synchronized
    override fun close() {
        environments.close()
        UastEnvironment.disposeApplicationEnvironment()
    }
}

/** A cache of compiler environments shared across lint runs, ordered from least to most recently used. */
class Environments : AutoCloseable {
    private val kept = LinkedHashMap<String, UastEnvironment>(8, 0.75f, true)

    fun find(key: String): UastEnvironment? =
        kept[key]

    /** Caches [environment] under [key] and disposes of the least recently used environments until at most [limit] remain. */
    fun keep(key: String, environment: UastEnvironment, limit: Int) {
        kept[key] = environment
        while (kept.size > limit) {
            val eldest = kept.entries.first()
            kept.remove(eldest.key)
            eldest.value.dispose()
        }
    }

    fun drop(key: String) {
        kept.remove(key)?.dispose()
    }

    override fun close() {
        kept.values.forEach { it.dispose() }
        kept.clear()
    }
}
