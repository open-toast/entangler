package com.toasttab.entangler.bridge.spotless

import com.diffplug.spotless.FormatterStep
import com.diffplug.spotless.LineEnding
import com.diffplug.spotless.Lint
import com.diffplug.spotless.SpotlessCache
import com.toasttab.entangler.bridge.Bridge
import com.toasttab.entangler.bridge.Reply
import com.toasttab.entangler.bridge.Request
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.ObjectInputStream
import java.io.ObjectStreamClass
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * A bridge that runs the steps of one format in order using the build's version of Spotless. The sync serializes the steps
 * configured by the build, and the bridge deserializes them. Calls may overlap.
 *
 * The request supplies `content`, the file's real `path`, the checkout `root`, `ending` (the output line ending) and the ordered
 * `steps`. Each step has a `name`, an `id`, the serialized `bytes` and a `local` map from each checkout-relative path the step
 * references to the file to read instead.
 *
 * The reply includes the formatted `content`, the names of the steps that changed it in `changed`, uncorrected issues in `lints`
 * and step failures in `failed`. Each lint gives the step, line in the formatted content, code and detail. Each failure names
 * the step that couldn't process the content and gives the reason.
 *
 * If a step can't be deserialized, the reply contains only `unable`, which explains why.
 */
class SpotlessBridge :
    Bridge,
    AutoCloseable {
    private class Asked(
        val name: String,
        val key: String,
        val step: FormatterStep
    )

    private val idle = ConcurrentHashMap<String, ConcurrentLinkedQueue<FormatterStep>>()

    override fun apply(request: Request): Reply {
        val root = request["root"] as String
        val asked = mutableListOf<Asked>()
        try {
            for (described in request["steps"] as List<*>) {
                val step = described as Map<*, *>
                val local = (step["local"] as Map<*, *>).entries.associate { (inside, place) -> inside as String to place as String }
                val key = "${step["id"]}|$root|$local"
                val thawed =
                    try {
                        idle[key]?.poll() ?: thaw(step["bytes"] as ByteArray, root, local)
                    } catch (failure: Exception) {
                        return mapOf("unable" to "${step["name"]}: $failure")
                    } catch (failure: LinkageError) {
                        return mapOf("unable" to "${step["name"]}: $failure")
                    }
                asked += Asked(step["name"] as String, key, thawed)
            }
            return run(asked, request["content"] as String, File(request["path"] as String), request["ending"] as String)
        } finally {
            asked.forEach(::keep)
        }
    }

    private fun run(asked: List<Asked>, original: String, file: File, ending: String): Reply {
        var content = LineEnding.toUnix(original)
        val saw = mutableListOf<String>()
        val thrown = mutableListOf<Throwable?>()
        val changed = mutableListOf<String>()
        for (one in asked) {
            saw += content
            thrown +=
                try {
                    val next = one.step.format(content, file)?.let(LineEnding::toUnix)
                    if (next != null && next != content) {
                        changed += one.name
                        content = next
                    }
                    null
                } catch (failure: Throwable) {
                    unlessFatal(failure)
                }
        }
        val lints = mutableListOf<List<String>>()
        val failed = mutableListOf<List<String>>()
        asked.forEachIndexed { index, one ->
            val first = thrown[index]
            val failure = if (first == null || saw[index] == content) first else again(one.step, content, file)
            val told = if (first == null) reported(one.step, content, file) else failure?.let(::lintsOf)
            when {
                told != null -> told.forEach { lints += listOf(one.name, it.lineStart.toString(), it.shortCode, it.detail.replace('\n', ' ')) }
                failure != null -> failed += listOf(one.name, failure.toString().lineSequence().first())
            }
        }
        return mapOf(
            "content" to if (ending == UNIX) content else content.replace(UNIX, ending),
            "changed" to changed,
            "lints" to lints,
            "failed" to failed,
        )
    }

    private fun again(step: FormatterStep, content: String, file: File): Throwable? =
        try {
            step.format(content, file)
            null
        } catch (failure: Throwable) {
            unlessFatal(failure)
        }

    private fun reported(step: FormatterStep, content: String, file: File): List<Lint> =
        try {
            step.lint(content, file).orEmpty()
        } catch (_: LinkageError) {
            emptyList()
        } catch (_: Exception) {
            emptyList()
        }

    private fun lintsOf(failure: Throwable): List<Lint>? =
        try {
            (failure as? Lint.Has)?.lints
        } catch (_: LinkageError) {
            null
        }

    private fun unlessFatal(failure: Throwable): Throwable =
        if (failure is VirtualMachineError) throw failure else failure

    private fun thaw(bytes: ByteArray, root: String, local: Map<String, String>): FormatterStep =
        Thawing(ByteArrayInputStream(bytes), javaClass.classLoader, root, local).use { it.readObject() as FormatterStep }

    private fun keep(asked: Asked) {
        if (idle.size >= KEY_LIMIT && !idle.containsKey(asked.key)) {
            release()
        }
        idle.computeIfAbsent(asked.key) { ConcurrentLinkedQueue() }.offer(asked.step)
    }

    private fun release() {
        for (key in idle.keys.toList()) {
            idle.remove(key)?.forEach { step ->
                try {
                    (step as? AutoCloseable)?.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    override fun close() {
        release()
        try {
            SpotlessCache.clearOnce(Any())
        } catch (_: LinkageError) {
        }
    }
}

private class Thawing(
    input: InputStream,
    private val loader: ClassLoader,
    private val root: String,
    private val local: Map<String, String>
) : ObjectInputStream(input) {
    init {
        enableResolveObject(true)
    }

    override fun resolveClass(desc: ObjectStreamClass): Class<*> =
        try {
            Class.forName(desc.name, false, loader)
        } catch (_: ClassNotFoundException) {
            super.resolveClass(desc)
        }

    override fun resolveObject(held: Any?): Any? =
        when (held) {
            is File -> placed(held.path)?.let(::File) ?: held
            is String -> placed(held) ?: held
            else -> held
        }

    private fun placed(path: String): String? {
        if (path != MARK && !path.startsWith("$MARK/")) {
            return null
        }
        val inside = path.removePrefix(MARK).removePrefix("/")
        return local[inside] ?: if (inside.isEmpty()) root else "$root/$inside"
    }
}

private const val MARK = "/@entangler-checkout@"
private const val UNIX = "\n"
private const val KEY_LIMIT = 64
