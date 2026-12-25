package com.toasttab.entangler.engine

import com.toasttab.entangler.Disk
import com.toasttab.entangler.bridge.Bridge
import com.toasttab.entangler.bridge.Reply
import com.toasttab.entangler.bridge.Request
import com.toasttab.entangler.sha256
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.deleteRecursively
import kotlin.io.path.writeText

internal class Hosted(
    val loader: URLClassLoader,
    @Volatile var usedAt: Long
) : AutoCloseable {
    val users = AtomicInteger()
    private val bridges = ConcurrentHashMap<String, Bridge>()

    @Suppress("UNCHECKED_CAST")
    fun ask(className: String, request: Request): Reply =
        withContextLoader(loader) {
            bridges.computeIfAbsent(className) { loader.loadClass(it).getDeclaredConstructor().newInstance() as Bridge }.apply(request)
        }

    override fun close() {
        for (bridge in bridges.values.filterIsInstance<AutoCloseable>()) {
            try {
                bridge.close()
            } catch (_: Exception) {
            }
        }
        loader.close()
    }
}

internal class Loaders(
    private val limit: Int
) {
    private val loaders = ConcurrentHashMap<String, Hosted>()
    private val requests = AtomicLong()

    fun borrow(name: String, classpath: List<Path>): Hosted {
        val request = requests.incrementAndGet()
        return loaders.compute(name) { _, kept ->
            (kept ?: Hosted(URLClassLoader(classpath.map { it.toUri().toURL() }.toTypedArray(), ClassLoader.getPlatformClassLoader()), request))
                .also {
                    it.users.incrementAndGet()
                    it.usedAt = request
                }
        }!!
    }

    fun release(hosted: Hosted) {
        hosted.users.decrementAndGet()
        val excess = loaders.size - limit
        if (excess <= 0) {
            return
        }
        val closing = mutableListOf<Hosted>()
        loaders.entries.filter { it.value.users.get() == 0 }.sortedBy { it.value.usedAt }.take(excess).forEach { (name, _) ->
            loaders.computeIfPresent(name) { _, kept -> if (kept.users.get() == 0) null.also { closing += kept } else kept }
        }
        closing.forEach(Hosted::close)
    }

    inline fun <T> use(name: String, classpath: List<Path>, block: (Hosted) -> T): T {
        val hosted = borrow(name, classpath)
        try {
            return block(hosted)
        } finally {
            release(hosted)
        }
    }

    fun ask(className: String, request: Request): List<Reply> =
        loaders.entries.sortedBy { it.value.usedAt }.mapNotNull { (name, _) ->
            val hosted = loaders.computeIfPresent(name) { _, kept -> kept.also { it.users.incrementAndGet() } } ?: return@mapNotNull null
            try {
                hosted.ask(className, request)
            } finally {
                release(hosted)
            }
        }
}

internal inline fun <T> withContextLoader(loader: ClassLoader, block: () -> T): T {
    val thread = Thread.currentThread()
    val previous = thread.contextClassLoader
    thread.contextClassLoader = loader
    try {
        return block()
    } finally {
        thread.contextClassLoader = previous
    }
}

internal interface Shadow : AutoCloseable {
    val root: Path
    val file: Path

    fun write(relPath: String, text: String): Path

    fun mirror(source: Path, relPath: String): Path?
}

internal class Shadows(
    private val base: Path,
    private val disk: Disk
) {
    private val counter = AtomicLong()
    private val kept = ConcurrentHashMap<String, Kept>()

    fun create(target: Target): Shadow =
        create(target.relPath, target.content)

    fun create(relPath: String, content: String): Shadow {
        val root = base.resolve("shadow/${ProcessHandle.current().pid()}-${counter.incrementAndGet()}")
        val file = root.resolve(relPath)
        file.parent.createDirectories()
        file.writeText(content)
        return Throwaway(root, file)
    }

    /**
     * Only one job at a time may hold the tree for [lane]. Opening it again replaces the target that closing it will delete.
     */
    fun kept(lane: String, target: Target): Shadow {
        val shadow = kept.computeIfAbsent(lane) { Kept(base.resolve("shadow/${ProcessHandle.current().pid()}-${sha256(lane).take(16)}"), disk) }
        shadow.open(target)
        return shadow
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    fun clear() {
        base.resolve("shadow").deleteRecursively()
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    private class Throwaway(
        override val root: Path,
        override val file: Path
    ) : Shadow {
        override fun write(relPath: String, text: String): Path =
            root.resolve(relPath).also {
                it.parent.createDirectories()
                it.writeText(text)
            }

        override fun mirror(source: Path, relPath: String): Path? {
            if (!Files.isRegularFile(source)) {
                return null
            }
            val copy = root.resolve(relPath)
            copy.parent.createDirectories()
            return Files.copy(source, copy)
        }

        override fun close() {
            root.deleteRecursively()
        }
    }

    private class Kept(
        override val root: Path,
        private val disk: Disk
    ) : Shadow {
        private val written = mutableMapOf<String, String>()
        private val directories = mutableSetOf<Path>()

        override lateinit var file: Path
            private set

        fun open(target: Target) {
            file = root.resolve(target.relPath)
            ensure(file.parent)
            file.writeText(target.content)
        }

        override fun write(relPath: String, text: String): Path {
            val destination = root.resolve(relPath)
            if (written[relPath] != text) {
                ensure(destination.parent)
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
                ensure(destination.parent)
                Files.copy(source, destination, StandardCopyOption.REPLACE_EXISTING)
                written[relPath] = stamp
            }
            return destination
        }

        override fun close() {
            file.deleteIfExists()
        }

        private fun ensure(directory: Path) {
            if (directories.add(directory)) {
                directory.createDirectories()
            }
        }
    }
}
