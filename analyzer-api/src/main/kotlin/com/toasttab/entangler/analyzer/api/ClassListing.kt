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

package com.toasttab.entangler.analyzer.api

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import java.util.concurrent.TimeUnit

/**
 * A snapshot of the class directories on the classpath. A compiler session reads each directory once and caches its contents,
 * so the session stays valid only while the files remain unchanged.
 */
data class ClassListing(
    private val directories: List<ListedDirectory>
) {
    /** A fingerprint of every file under the class directories, based on its path, size and modification time. */
    val contents: String = directories.joinToString("|") { it.contents }

    /**
     * Returns true if the class directories still match the listing. Each call checks the directories on disk. Adding,
     * removing or renaming a file invalidates the listing. So does rewriting a Kotlin module marker, which the Kotlin
     * compiler does every time it compiles into a directory.
     *
     * An in-place rewrite of any other file invalidates the listing only if a write occurred in the directories in the two
     * seconds before they were listed. Otherwise, the next listing picks up the change.
     */
    fun current(): Boolean =
        changed() == null

    /** Returns the first directory that [current] reports has changed since it was listed, or null if none changed. */
    fun changed(): Path? =
        directories.firstOrNull { !it.current() }?.root

    /** Returns a new listing with the directories from [other] appended to this listing. */
    operator fun plus(other: ClassListing): ClassListing =
        ClassListing(directories + other.directories)

    companion object {
        /** Lists the class directories in [entries] as of [now]. Skips jars. */
        fun of(entries: List<Path>, now: Instant): ClassListing =
            of(entries) { ListedDirectory.of(it, now) }

        /** Lists the class directories in [entries] using [listed] for each directory. Skips jars. */
        fun of(entries: List<Path>, listed: (Path) -> ListedDirectory): ClassListing =
            ClassListing(entries.filter { !it.toString().endsWith(JAR) }.map(listed))
    }
}

/**
 * A snapshot of one class directory.
 *
 * @property root the path to the class directory, which may not exist yet
 * @property contents a digest of the path, size and modification time of every file under [root]
 * @param written modification times for [root], its subdirectories and its Kotlin module markers, in nanoseconds since the
 *     epoch. The time is -1 if [root] isn't a directory. Adding, removing or renaming an entry changes its directory's
 *     modification time.
 * @param settled true if all recorded times were more than two seconds before the listing. Two writes within the same tick
 *     of the filesystem clock can have the same timestamp.
 */
data class ListedDirectory(
    val root: Path,
    val contents: String,
    private val written: Map<Path, Long>,
    private val settled: Boolean
) {
    internal fun current(): Boolean =
        if (settled) written.all { (file, time) -> writtenAt(file, file == root) == time } else Listing(root).read() == contents

    companion object {
        /** Lists the class directory at [root] as of [now]. */
        fun of(root: Path, now: Instant): ListedDirectory {
            val listing = Listing(root)
            val contents = listing.read()
            val settled = now.minus(SETTLED).let { TimeUnit.SECONDS.toNanos(it.epochSecond) + it.nano }
            return ListedDirectory(root, contents, listing.written, listing.written.values.all { it < settled })
        }
    }
}

private class Listing(
    val root: Path
) {
    val written = mutableMapOf<Path, Long>()
    private val digest = MessageDigest.getInstance("SHA-256")

    fun read(): String {
        val time = writtenAt(root, true)
        written[root] = time
        if (time != MISSING) {
            digest.update("$root\n".toByteArray())
            list(root, markers = false)
        }
        return HexFormat.of().formatHex(digest.digest())
    }

    private fun list(directory: Path, markers: Boolean) {
        val names =
            try {
                Files.newDirectoryStream(directory).use { entries -> entries.map { it.fileName.toString() }.sorted() }
            } catch (_: IOException) {
                digest.update(UNREAD)
                return
            }
        for (name in names) {
            val file = directory.resolve(name)
            val facts = attributes(file, false)
            val time = facts?.lastModifiedTime()?.to(TimeUnit.NANOSECONDS) ?: MISSING
            when {
                facts == null -> digest.update("$name\n".toByteArray())

                facts.isDirectory -> {
                    digest.update("$name/\n".toByteArray())
                    written[file] = time
                    list(file, markers = directory == root && name == META_INF)
                }

                else -> {
                    digest.update("$name\u0000$time\u0000${facts.size()}\n".toByteArray())
                    if (markers && name.endsWith(MODULE_MARKER)) {
                        written[file] = time
                    }
                }
            }
        }
        digest.update(END)
    }
}

private fun writtenAt(file: Path, root: Boolean): Long =
    attributes(file, root)?.takeIf { !root || it.isDirectory }?.lastModifiedTime()?.to(TimeUnit.NANOSECONDS) ?: MISSING

private fun attributes(file: Path, followed: Boolean): BasicFileAttributes? =
    try {
        if (followed) {
            Files.readAttributes(file, BasicFileAttributes::class.java)
        } else {
            Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }
    } catch (_: IOException) {
        null
    }

private val SETTLED = Duration.ofSeconds(2)

private const val MISSING = -1L
private const val JAR = ".jar"
private const val META_INF = "META-INF"
private const val MODULE_MARKER = ".kotlin_module"
private val UNREAD = "?\n".toByteArray()
private val END = "\u0000\n".toByteArray()
