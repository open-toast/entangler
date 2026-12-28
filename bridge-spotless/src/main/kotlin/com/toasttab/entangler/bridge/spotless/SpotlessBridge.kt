package com.toasttab.entangler.bridge.spotless

import com.diffplug.spotless.FormatterStep
import com.diffplug.spotless.LineEnding
import com.diffplug.spotless.Lint
import com.diffplug.spotless.SpotlessCache
import com.toasttab.entangler.bridge.protocol.SpotlessFailure
import com.toasttab.entangler.bridge.protocol.SpotlessFormatted
import com.toasttab.entangler.bridge.protocol.SpotlessLint
import com.toasttab.entangler.bridge.protocol.SpotlessProtocol
import com.toasttab.entangler.bridge.protocol.SpotlessReply
import com.toasttab.entangler.bridge.protocol.SpotlessRequest
import com.toasttab.entangler.bridge.protocol.SpotlessUnreadable
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.ObjectInputStream
import java.io.ObjectStreamClass
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * A formatter that runs the steps of one Spotless format in the order configured by the build. It uses the build's version of
 * Spotless and deserializes the steps saved during sync. Calls may overlap.
 *
 * Both the steps and the code Spotless loads for them cache settings. If a request reports different settings file contents
 * from the previous request, the bridge waits until no requests are using the cached steps or Spotless class loaders, then
 * discards both and deserializes the steps again.
 */
class SpotlessBridge :
    SpotlessProtocol,
    AutoCloseable {
    private class Asked(
        val name: String,
        val key: String,
        val step: FormatterStep,
        val file: File?
    )

    private val idle = ConcurrentHashMap<String, ConcurrentLinkedQueue<FormatterStep>>()
    private val configs = ConcurrentHashMap<String, String>()
    private val running = ReentrantReadWriteLock()

    override fun format(request: SpotlessRequest): SpotlessReply {
        val changed = request.configs.count { (file, holds) -> configs.put(file, holds).let { it != null && it != holds } }
        if (changed > 0) {
            running.write(::forget)
        }
        return running.read { formatted(request) }
    }

    private fun formatted(request: SpotlessRequest): SpotlessReply {
        val asked = mutableListOf<Asked>()
        try {
            for (step in request.steps) {
                val key = "${step.id}|${request.root}|${step.local}"
                val thawed =
                    try {
                        idle[key]?.poll() ?: thaw(step.bytes, request.root, step.local)
                    } catch (failure: Throwable) {
                        return SpotlessUnreadable("${step.name}: ${unlessFatal(failure)}")
                    }
                asked += Asked(step.name, key, thawed, step.file?.let(::File))
            }
            return run(asked, request.content, File(request.path), request.ending)
        } finally {
            asked.forEach(::keep)
        }
    }

    private fun run(asked: List<Asked>, original: String, file: File, ending: String): SpotlessReply {
        var content = LineEnding.toUnix(original)
        val saw = mutableListOf<String>()
        val thrown = mutableListOf<Throwable?>()
        val changed = mutableListOf<String>()
        for (one in asked) {
            saw += content
            thrown +=
                try {
                    val next = one.step.format(content, one.file ?: file)?.let(LineEnding::toUnix)
                    if (next != null && next != content) {
                        changed += one.name
                        content = next
                    }
                    null
                } catch (failure: Throwable) {
                    unlessFatal(failure)
                }
        }
        val lints = mutableListOf<SpotlessLint>()
        val failed = mutableListOf<SpotlessFailure>()
        asked.forEachIndexed { index, one ->
            val first = thrown[index]
            val handed = one.file ?: file
            var failure = if (first == null || saw[index] == content) first else again(one.step, content, handed)
            val told =
                if (first == null) {
                    try {
                        reported(one.step, content, handed)
                    } catch (unable: Exception) {
                        failure = unable
                        null
                    }
                } else {
                    failure?.let(::lintsOf)
                }
            when {
                told != null -> told.forEach { lints += SpotlessLint(it.lineStart, it.shortCode, it.detail.replace('\n', ' ')) }
                failure != null -> failed += SpotlessFailure(one.name, failure.toString().lineSequence().first())
            }
        }
        return SpotlessFormatted(if (ending == UNIX) content else content.replace(UNIX, ending), changed, lints, failed)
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
            val steps = idle.remove(key) ?: continue
            while (true) {
                val step = steps.poll() ?: break
                try {
                    (step as? AutoCloseable)?.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun forget() {
        release()
        try {
            SpotlessCache.clearOnce(Any())
        } catch (_: LinkageError) {
        }
    }

    override fun close() {
        forget()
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
