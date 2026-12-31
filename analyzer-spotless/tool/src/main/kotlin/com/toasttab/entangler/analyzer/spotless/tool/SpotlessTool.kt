/*
 * Copyright (c) 2026 Toast, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.toasttab.entangler.analyzer.spotless.tool

import com.diffplug.spotless.FormatterStep
import com.diffplug.spotless.LineEnding
import com.diffplug.spotless.Lint
import com.diffplug.spotless.SpotlessCache
import com.toasttab.entangler.analyzer.api.tool.Rewrite
import com.toasttab.entangler.analyzer.api.tool.ToolFinding
import com.toasttab.entangler.analyzer.api.tool.ToolHalf
import com.toasttab.entangler.analyzer.api.tool.ToolOutcome
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import com.toasttab.entangler.analyzer.spotless.settings.ANY
import com.toasttab.entangler.analyzer.spotless.settings.FAILED
import com.toasttab.entangler.analyzer.spotless.settings.SpotlessSettings
import com.toasttab.entangler.analyzer.spotless.settings.UNCORRECTED
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.ObjectInputStream
import java.io.ObjectStreamClass
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * A formatter that runs one format's steps using the build's version of Spotless. It deserializes the steps that the build
 * configured and the sync saved. Calls may overlap.
 *
 * Both the steps and the code Spotless loads for them cache settings files. When a request reports a change to a settings
 * file, the tool waits for active requests to finish before releasing the cached steps and Spotless class loaders. It then
 * reloads the steps.
 *
 * If a step can't be deserialized, the tool can't run. If a step can't process the content, the tool marks the reply as
 * unsure and names the step in a finding with severity [FAILED].
 */
class SpotlessTool :
    ToolHalf<SpotlessSettings>,
    AutoCloseable {
    private class Asked(
        val name: String,
        val key: String,
        val step: FormatterStep,
        val file: File?,
        val unreported: List<String>
    )

    private val idle = ConcurrentHashMap<String, ConcurrentLinkedQueue<FormatterStep>>()
    private val configs = ConcurrentHashMap<String, String>()
    private val running = ReentrantReadWriteLock()

    override fun analyze(request: ToolRequest<SpotlessSettings>): ToolReply {
        val changed = request.settings.configs.count { (file, holds) -> configs.put(file, holds).let { it != null && it != holds } }
        if (changed > 0) {
            running.write(::forget)
        }
        return running.read { formatted(request) }
    }

    override fun trim(idle: Duration): Int =
        0

    override fun release(environments: List<String>): Int =
        0

    override fun count(): Int =
        0

    private fun formatted(request: ToolRequest<SpotlessSettings>): ToolReply {
        val asked = mutableListOf<Asked>()
        try {
            for (step in request.settings.steps) {
                val key = "${step.id}|${request.checkout}|${step.local}"
                val thawed =
                    try {
                        idle[key]?.poll() ?: thaw(step.bytes, request.checkout, step.local)
                    } catch (failure: Throwable) {
                        val note = "${step.name}: ${unlessFatal(failure)}"
                        return ToolReply(ToolOutcome.UNABLE, note, emptyList(), emptyList(), null, false)
                    }
                asked += Asked(step.name, key, thawed, step.file?.let(::File), step.unreported)
            }
            return run(asked, request.content, File(request.path), request.settings.ending)
        } finally {
            asked.forEach(::keep)
        }
    }

    private fun run(asked: List<Asked>, original: String, file: File, ending: String): ToolReply {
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
        val lints = mutableListOf<ToolFinding>()
        val failed = mutableListOf<ToolFinding>()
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
                told != null ->
                    told.filter { ANY !in one.unreported && it.shortCode !in one.unreported }.forEach {
                        lints += ToolFinding(it.shortCode, it.detail.replace('\n', ' '), file.path, it.lineStart, 0, UNCORRECTED)
                    }

                failure != null && !excused(one, failure) ->
                    failed += ToolFinding(one.name, failure.toString().lineSequence().first(), file.path, 0, 0, FAILED)
            }
        }
        val rewrite = Rewrite(if (ending == UNIX) content else content.replace(UNIX, ending), changed)
        return ToolReply(if (failed.isEmpty()) ToolOutcome.TOLD else ToolOutcome.UNSURE, null, lints + failed, emptyList(), rewrite, false)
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

    private fun excused(one: Asked, failure: Throwable): Boolean =
        ANY in one.unreported ||
            try {
                val made = Lint::class.java.getDeclaredMethod("createFromThrowable", FormatterStep::class.java, Throwable::class.java)
                made.isAccessible = true
                (made.invoke(null, one.step, failure) as Lint).shortCode in one.unreported
            } catch (_: ReflectiveOperationException) {
                false
            } catch (_: LinkageError) {
                false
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
