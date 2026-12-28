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

import com.github.benmanes.caffeine.cache.Caffeine
import com.toasttab.entangler.Disk
import com.toasttab.entangler.analyzer.api.KeptTree
import com.toasttab.entangler.analyzer.api.sha256
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.deleteRecursively
import kotlin.io.path.writeText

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
        Caffeine
            .newBuilder()
            .expireAfterAccess(idle)
            .ticker { now().toNanos() }
            .executor(Runnable::run)
            .removalListener<String, Shadow> { _, shadow, _ -> shadow?.discard() }
            .build<String, Shadow>()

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
