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

package com.toasttab.entangler

import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import com.toasttab.entangler.analyzer.api.FileFacts
import com.toasttab.entangler.analyzer.api.sha256
import com.toasttab.entangler.workspace.readSource
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.DigestInputStream
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries

internal class Disk(
    private val spans: Spans,
    fresh: Duration,
    unused: Duration,
    now: () -> Duration,
    private val clock: () -> Instant,
) : FileFacts {
    private class Read<V>(
        val stamp: String,
        val value: V
    )

    private val stamps = Fresh<Path, String>(spans, fresh)
    private val listings = kept<List<Path>>(unused, now)
    private val hashes = kept<String>(unused, now)
    private val texts = kept<String>(unused, now)
    private val packages = kept<Set<String>>(unused, now)
    private val names = kept<Set<String>>(unused, now)
    private val sources = kept<String>(unused, now)

    /**
     * Keep entry names in the stamp because two additions within one tick of the file system clock can leave the directory
     * timestamp unchanged.
     */
    override fun stamp(files: List<Path?>): String =
        files.joinToString("|", transform = ::stamp)

    override fun stamp(file: Path?): String =
        if (file == null) MISSING else stamps.get(file, ::stampOf)

    fun changed(file: Path) {
        stamps.forget(file)
    }

    fun changed() {
        stamps.clear()
    }

    override fun exists(file: Path): Boolean =
        stamp(file) != MISSING

    override fun identity(files: List<Path?>): String =
        files.joinToString("|") { file ->
            val stamp = stamp(file)
            if (file == null || stamp == MISSING) MISSING else remembered(hashes, file, stamp) { sha256(file) }
        }

    override fun text(file: Path): String? {
        val stamp = stamp(file)
        return if (stamp == MISSING) null else remembered(texts, file, stamp) { Files.readString(file) }
    }

    override fun source(file: Path): String? {
        spans.current()?.count(SOURCES)
        return readSource(file)
    }

    /**
     * A write during the read can share the previous write's change time if the two are within [SETTLED] of each other.
     * Matching stamps alone can therefore cache stale content.
     */
    override fun sourceName(file: Path): String? {
        val seen = seen(file)
        if (seen != null) {
            sources.getIfPresent(file)?.takeIf { it.stamp == seen.stamp }?.let { return it.value }
        }
        val began = clock()
        val name = sha256(source(file) ?: return null)
        if (seen != null && seen.changed.plus(SETTLED).isBefore(began) && seen(file)?.stamp == seen.stamp) {
            sources.put(file, Read(seen.stamp, name))
        }
        return name
    }

    fun held(file: Path): String? =
        told(file)?.stamp

    fun unchanged(file: Path): Duration? =
        seen(file)?.let { Duration.between(it.changed, clock()) }

    fun differing(was: String, now: String?): String {
        val before = was.split(FACTS)
        val after = now?.split(FACTS)
        return when {
            after == null -> "nothing any more"

            now == MISSING -> "that it is gone"

            was == MISSING -> "that it is there, which it was not"

            else ->
                listOfNotNull(
                    "another file".takeIf { before.take(FILE_FACTS) != after.take(FILE_FACTS) },
                    "another size".takeIf { before.getOrNull(FILE_FACTS) != after.getOrNull(FILE_FACTS) },
                    "another time of last modification".takeIf { before.getOrNull(FILE_FACTS + 1) != after.getOrNull(FILE_FACTS + 1) },
                    "another time of last change".takeIf { before.getOrNull(FILE_FACTS + 2) != after.getOrNull(FILE_FACTS + 2) },
                ).joinToString(", ")
        }
    }

    fun settled(file: Path): String? {
        val now = clock()
        val seen = told(file) ?: return null
        return seen.stamp.takeIf { seen === GONE || seen.changed.plus(SETTLED).isBefore(now) }
    }

    override fun names(file: Path, told: (String) -> Set<String>): Set<String> =
        remembered(names, file, stamp(file)) { runCatching { told(Files.readString(file)) }.getOrDefault(emptySet()) }

    override fun packages(classes: Path): Set<String> =
        remembered(packages, classes, stamp(classes)) { runCatching { packagesOf(classes) }.getOrDefault(emptySet()) }

    override fun jars(directory: Path): List<Path> =
        remembered(listings, directory, stamp(directory)) {
            if (directory.isDirectory()) directory.listDirectoryEntries("*.jar").sorted() else emptyList()
        }

    private fun <V : Any> kept(unused: Duration, now: () -> Duration): Cache<Path, Read<V>> =
        Caffeine.newBuilder().expireAfterAccess(unused).ticker { now().toNanos() }.build()

    private fun <V : Any> remembered(known: Cache<Path, Read<V>>, file: Path, stamp: String, read: () -> V): V {
        known.getIfPresent(file)?.takeIf { it.stamp == stamp }?.let { return it.value }
        return read().also { known.put(file, Read(stamp, it)) }
    }

    private fun stampOf(file: Path): String =
        try {
            file.fileSystem
                .provider()
                .readAttributesIfExists(file, BasicFileAttributes::class.java)
                ?.let { "$file:${it.lastModifiedTime().to(TimeUnit.NANOSECONDS)}:${it.size()}${if (it.isDirectory) entries(file) else ""}" }
                ?: MISSING
        } catch (_: IOException) {
            MISSING
        }

    private fun seen(file: Path): Seen? =
        told(file)?.takeIf { it !== GONE }

    private fun told(file: Path): Seen? =
        try {
            val facts = Files.readAttributes(file, SEEN)
            val changed = facts.getValue("ctime") as FileTime
            val modified = facts.getValue("lastModifiedTime") as FileTime
            val stamp =
                listOf(facts["dev"], facts["ino"], facts["size"], modified.to(TimeUnit.NANOSECONDS), changed.to(TimeUnit.NANOSECONDS))
                    .joinToString(FACTS)
            Seen(stamp, changed.toInstant())
        } catch (_: NoSuchFileException) {
            GONE
        } catch (_: Exception) {
            GONE.takeIf { Files.notExists(file) }
        }

    private fun entries(directory: Path): String =
        Files.newDirectoryStream(directory).use { entries ->
            ":" + sha256(entries.map { it.fileName.toString() }.sorted().joinToString("\u0000"))
        }
}

private const val MISSING = "-"

private class Seen(
    val stamp: String,
    val changed: Instant
)

private val GONE = Seen(MISSING, Instant.MIN)
private const val SEEN = "unix:dev,ino,size,lastModifiedTime,ctime"

private const val FACTS = ":"
private const val FILE_FACTS = 2

private val SETTLED: Duration = Duration.ofSeconds(2)
private const val CLASS = ".class"

private fun packagesOf(classes: Path): Set<String> {
    val names =
        if (classes.isDirectory()) {
            Files.walk(classes).use { walked ->
                walked.filter { it.toString().endsWith(CLASS) }.map { classes.relativize(it).toString() }.toList()
            }
        } else {
            ZipFile(classes.toFile()).use { jar -> jar.entries().asSequence().map { it.name }.filter { it.endsWith(CLASS) }.toList() }
        }
    return names.filter { '/' in it && !it.startsWith("META-INF/") }.mapTo(mutableSetOf()) { it.substringBeforeLast('/').replace('/', '.') }
}

internal fun sha256(file: Path): String {
    val digest = MessageDigest.getInstance("SHA-256")
    DigestInputStream(Files.newInputStream(file), digest).use { it.transferTo(OutputStream.nullOutputStream()) }
    return HexFormat.of().formatHex(digest.digest())
}
