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

package com.toasttab.entangler.engine

import com.toasttab.entangler.analyzer.api.ToolPool
import com.toasttab.entangler.analyzer.api.tool.ToolHalf
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.ServiceLoader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal class Hosted<S : Any>(
    private val loader: URLClassLoader
) {
    val users = AtomicInteger()

    @Volatile
    var usedAt = 0L

    private val halves = ConcurrentHashMap<String, ToolHalf<S>>()

    fun <T> ask(user: String, call: (ToolHalf<S>) -> T): T =
        within { call(halves.computeIfAbsent(user) { create() }) }

    fun <T : Any> askCreated(user: String, call: (ToolHalf<S>) -> T): T? =
        halves[user]?.let { half -> within { call(half) } }

    fun close() {
        within {
            for (half in halves.values) {
                try {
                    (half as? AutoCloseable)?.close()
                } catch (_: Exception) {
                }
            }
        }
        loader.close()
    }

    /**
     * Run [block] on a fresh thread because state the tool leaves on a reused thread can keep its class loader alive.
     */
    private fun <T> within(block: () -> T): T {
        var answer: Result<T>? = null
        Thread
            .ofVirtual()
            .name(THREAD)
            .start {
                Thread.currentThread().contextClassLoader = loader
                answer = runCatching(block)
            }
            .join()
        return checkNotNull(answer).getOrThrow()
    }

    @Suppress("UNCHECKED_CAST")
    private fun create(): ToolHalf<S> =
        ServiceLoader.load(ToolHalf::class.java, loader).first() as ToolHalf<S>
}

internal class Loaders<S : Any>(
    settings: Class<S>
) : ToolPool<S> {
    private val loaders = ConcurrentHashMap<String, Hosted<S>>()
    private val requests = AtomicLong()
    private val spared = AtomicLong()
    private val parent = SharedParent(listOf(ToolHalf::class.java.packageName, settings.packageName))

    private fun borrow(name: String, classpath: List<Path>): Hosted<S> {
        val request = requests.incrementAndGet()
        return checkNotNull(
            loaders.compute(name) { _, kept ->
                (kept ?: Hosted(URLClassLoader(classpath.map { it.toUri().toURL() }.toTypedArray(), parent)))
                    .also {
                        it.users.incrementAndGet()
                        it.usedAt = request
                    }
            }
        )
    }

    private fun release(hosted: Hosted<S>) {
        hosted.users.decrementAndGet()
        val excess = loaders.size - LOADER_LIMIT
        if (excess <= 0) {
            return
        }
        val closing = mutableListOf<Hosted<S>>()
        loaders.entries.filter { it.value.users.get() == 0 }.sortedBy { it.value.usedAt }.take(excess).forEach { (name, _) ->
            loaders.computeIfPresent(name) { _, kept -> if (kept.users.get() == 0) null.also { closing += kept } else kept }
        }
        closing.forEach { it.close() }
    }

    fun shed(): Int {
        val closing = mutableListOf<Hosted<S>>()
        loaders.keys.forEach { name ->
            loaders.computeIfPresent(name) { _, kept -> if (kept.users.get() == 0) null.also { closing += kept } else kept }
        }
        closing.forEach { it.close() }
        return closing.size
    }

    fun spare(): Spared {
        val before = spared.getAndSet(requests.get())
        val closing = mutableListOf<Hosted<S>>()
        loaders.keys.forEach { name ->
            loaders.computeIfPresent(name) { _, kept ->
                if (kept.users.get() == 0 && kept.usedAt <= before) null.also { closing += kept } else kept
            }
        }
        closing.forEach { it.close() }
        return Spared(closing.size, loaders.size)
    }

    override fun <T> ask(user: String, name: String, classpath: List<Path>, call: (ToolHalf<S>) -> T): T {
        val hosted = borrow(name, classpath)
        try {
            return hosted.ask(user, call)
        } finally {
            release(hosted)
        }
    }

    override fun <T : Any> askCreated(user: String, call: (ToolHalf<S>) -> T): List<T> =
        loaders.entries.sortedBy { it.value.usedAt }.mapNotNull { (name, _) ->
            val hosted = loaders.computeIfPresent(name) { _, kept -> kept.also { it.users.incrementAndGet() } } ?: return@mapNotNull null
            try {
                hosted.askCreated(user, call)
            } finally {
                release(hosted)
            }
        }
}

internal data class Spared(
    val closed: Int,
    val left: Int,
) {
    operator fun plus(other: Spared): Spared =
        Spared(closed + other.closed, left + other.left)
}

private class SharedParent(
    shared: List<String>
) : ClassLoader(getPlatformClassLoader()) {
    private val worker = SharedParent::class.java.classLoader
    private val prefixes = shared.map { "$it." }

    override fun loadClass(name: String, resolve: Boolean): Class<*> =
        if (prefixes.any { name.startsWith(it) && name.indexOf('.', it.length) < 0 }) worker.loadClass(name) else super.loadClass(name, resolve)
}

private const val LOADER_LIMIT = 2
private const val THREAD = "tool half"
