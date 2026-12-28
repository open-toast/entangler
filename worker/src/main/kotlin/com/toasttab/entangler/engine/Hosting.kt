package com.toasttab.entangler.engine

import com.github.benmanes.caffeine.cache.Caffeine
import com.toasttab.entangler.Disk
import com.toasttab.entangler.analyzer.api.KeptTree
import com.toasttab.entangler.analyzer.api.ToolPool
import com.toasttab.entangler.analyzer.api.tool.ToolHalf
import com.toasttab.entangler.sha256
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.util.ServiceLoader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.deleteRecursively
import kotlin.io.path.writeText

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
        for (half in halves.values) {
            try {
                (half as? AutoCloseable)?.close()
            } catch (_: Exception) {
            }
        }
        loader.close()
    }

    private fun <T> within(block: () -> T): T {
        val thread = Thread.currentThread()
        val previous = thread.contextClassLoader
        thread.contextClassLoader = loader
        try {
            return block()
        } finally {
            thread.contextClassLoader = previous
        }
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
    private val parent = SharedParent(listOf(ToolHalf::class.java.packageName, settings.packageName))

    private fun borrow(name: String, classpath: List<Path>): Hosted<S> {
        val request = requests.incrementAndGet()
        return loaders.compute(name) { _, kept ->
            (kept ?: Hosted(URLClassLoader(classpath.map { it.toUri().toURL() }.toTypedArray(), parent)))
                .also {
                    it.users.incrementAndGet()
                    it.usedAt = request
                }
        }!!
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

private class SharedParent(
    shared: List<String>
) : ClassLoader(getPlatformClassLoader()) {
    private val worker = SharedParent::class.java.classLoader
    private val prefixes = shared.map { "$it." }

    override fun loadClass(name: String, resolve: Boolean): Class<*> =
        if (prefixes.any { name.startsWith(it) && name.indexOf('.', it.length) < 0 }) worker.loadClass(name) else super.loadClass(name, resolve)
}

private const val LOADER_LIMIT = 2

internal class Shadow(
    override val root: Path,
    private val disk: Disk
) : KeptTree {
    val turn = ReentrantLock(true)
    private val written = mutableMapOf<String, String>()

    override lateinit var file: Path
        private set

    fun open(relPath: String, content: String) {
        file = root.resolve(relPath)
        written.remove(relPath)
        file.parent.createDirectories()
        file.writeText(content)
    }

    override fun write(relPath: String, text: String): Path {
        val destination = root.resolve(relPath)
        if (written[relPath] != text) {
            destination.parent.createDirectories()
            destination.writeText(text)
            written[relPath] = text
        }
        return destination
    }

    override fun mirror(source: Path, relPath: String): Path? {
        val destination = root.resolve(relPath)
        val stamp = disk.stamp(source)
        val known = written[relPath]
        if (!disk.exists(source)) {
            if (known != null) {
                destination.deleteIfExists()
                written.remove(relPath)
            }
            return null
        }
        if (known != stamp) {
            destination.parent.createDirectories()
            Files.copy(source, destination, StandardCopyOption.REPLACE_EXISTING)
            written[relPath] = stamp
        }
        return destination
    }

    override fun keep(directory: String, kept: Collection<String>) {
        val staying = kept.toSet()
        val files = runCatching { Files.walk(root.resolve(directory)).use { walk -> walk.filter(Files::isRegularFile).toList() } }
        for (left in files.getOrDefault(emptyList())) {
            val relPath = root.relativize(left).toString()
            if (left != file && relPath !in staying) {
                left.deleteIfExists()
                written.remove(relPath)
            }
        }
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    fun discard() {
        turn.withLock {
            written.clear()
            root.deleteRecursively()
        }
    }
}

internal class Shadows(
    private val base: Path,
    private val disk: Disk,
    idle: Duration,
    now: () -> Duration
) {
    private val counter = AtomicLong()
    private val kept =
        Caffeine.newBuilder().expireAfterAccess(idle).ticker { now().toNanos() }.executor(Runnable::run)
            .removalListener<String, Shadow> { _, shadow, _ -> shadow?.discard() }.build<String, Shadow>()

    /**
     * Writes [content] to [relPath] in a temporary tree, calls [block] with the file's path and returns its result. Deletes
     * the tree afterward.
     */
    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    fun <T> copy(relPath: String, content: String, block: (Path) -> T): T {
        val root = base.resolve("shadow/${ProcessHandle.current().pid()}-${counter.incrementAndGet()}")
        val file = root.resolve(relPath)
        try {
            file.parent.createDirectories()
            file.writeText(content)
            return block(file)
        } finally {
            root.deleteRecursively()
        }
    }

    /**
     * Calls [block] with exclusive access to the tree for [key] and returns its result. The tree contains [content] at
     * [relPath]. Unchanged files aren't rewritten. Only the file under analysis is removed afterward, leaving the rest of the
     * tree for reuse.
     */
    fun <T> kept(key: String, relPath: String, content: String, block: (Shadow) -> T): T {
        val shadow = kept.get(key) { Shadow(base.resolve("shadow/${ProcessHandle.current().pid()}-${sha256(key).take(16)}"), disk) }
        return shadow.turn.withLock {
            shadow.open(relPath, content)
            try {
                block(shadow)
            } finally {
                shadow.file.deleteIfExists()
            }
        }
    }

    /** Deletes the tree for [key] unless it's in use. */
    fun release(key: String) {
        val shadow = kept.getIfPresent(key) ?: return
        if (shadow.turn.tryLock()) {
            try {
                kept.invalidate(key)
            } finally {
                shadow.turn.unlock()
            }
        }
    }

    /** Deletes cached trees that have been unused for the configured idle period. */
    fun trim() {
        kept.cleanUp()
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    fun clear() {
        base.resolve("shadow").deleteRecursively()
    }
}
