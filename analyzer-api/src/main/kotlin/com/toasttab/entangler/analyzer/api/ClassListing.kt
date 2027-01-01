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
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import java.util.concurrent.TimeUnit

/**
 * A snapshot of the jars, class directories and all files under those directories on the classpath. A compiler session reads
 * each directory and jar once and caches its contents, so the session stays valid only while the files remain unchanged.
 */
data class ClassListing(
    private val entries: List<ListedEntry>
) {
    /**
     * A fingerprint of each classpath entry and every file under each directory, based on path, file system identity, size,
     * modification time and change time. The file system updates the change time on every write. Programs cannot set it
     * directly.
     */
    val contents: String = entries.joinToString("|") { it.contents }

    /**
     * The path to the first entry whose contents the listing can't verify, or null if it can verify every entry. Either the
     * file system reported no change time or the entry changed less than two seconds before the listing. Another write within
     * the same clock tick could leave the timestamp unchanged, so a session could read either version under the same
     * [contents] identifier.
     */
    val unsettled: Path? = entries.firstOrNull { it.unsettled }?.root

    /**
     * The earliest time a fresh listing can verify every entry if nothing else changes. Null if all entries have
     * already settled or the file system omits a change timestamp, in which case waiting won't help.
     */
    val settles: Instant? =
        entries
            .filter { it.unsettled }
            .map { it.settles }
            .takeIf { times -> times.isNotEmpty() && times.none { it == null } }
            ?.maxOf { checkNotNull(it) }

    /**
     * Returns true if the classpath entries still match the listing. Each call checks every file on disk. If [unsettled]
     * is null, a true result means nothing has been written to the entries since they were listed.
     */
    fun current(): Boolean =
        changed() == null

    /** Returns the first entry that [current] reports has changed since it was listed, or null if none changed. */
    fun changed(): Path? =
        entries.firstOrNull { !it.current() }?.root

    /** Returns a new listing with the entries from [other] appended to this listing. */
    operator fun plus(other: ClassListing): ClassListing =
        ClassListing(entries + other.entries)

    companion object {
        /** Lists [entries] as of [now]. */
        fun of(entries: List<Path>, now: Instant): ClassListing =
            of(entries) { ListedEntry.of(it, now) }

        /** Lists [entries] using [listed] for each path. */
        fun of(entries: List<Path>, listed: (Path) -> ListedEntry): ClassListing =
            ClassListing(entries.map(listed))
    }
}

/**
 * A snapshot of one classpath entry.
 *
 * @property root the path to a class directory or jar, which may not exist yet
 * @property contents the identifier for [root] and every file under it, as described by [ClassListing.contents]
 * @property unsettled true if the entry or anything under it changed less than two seconds before the listing or lacks a
 *     change timestamp
 * @property settles the time two seconds after the last change to an [unsettled] entry, or null if any change timestamp is
 *     missing or the entry has already settled
 */
data class ListedEntry(
    val root: Path,
    val contents: String,
    val unsettled: Boolean,
    val settles: Instant?,
) {
    internal fun current(): Boolean =
        Listing(root).read() == contents

    companion object {
        /** Lists the classpath entry at [root] as of [now]. */
        fun of(root: Path, now: Instant): ListedEntry {
            val listing = Listing(root)
            val contents = listing.read()
            val settled = now.minus(SETTLED).let { TimeUnit.SECONDS.toNanos(it.epochSecond) + it.nano }
            val unsettled = listing.untimed || listing.latest >= settled
            val settles = Instant.ofEpochSecond(0, listing.latest).plus(SETTLED).takeIf { unsettled && !listing.untimed }
            return ListedEntry(root, contents, unsettled, settles)
        }
    }
}

private class Seen(
    val directory: Boolean,
    val named: String,
    val changed: Long?
)

private class Listing(
    val root: Path
) {
    var latest = MISSING
        private set

    var untimed = false
        private set

    private val digest = MessageDigest.getInstance("SHA-256")

    fun read(): String {
        val facts = seen(root, true)
        if (facts != null) {
            note(facts)
            digest.update("$root\u0000${facts.named}\n".toByteArray())
            if (facts.directory) {
                list(root)
            }
        }
        return HexFormat.of().formatHex(digest.digest())
    }

    private fun list(directory: Path) {
        val names =
            try {
                Files.newDirectoryStream(directory).use { entries -> entries.map { it.fileName.toString() }.sorted() }
            } catch (_: IOException) {
                digest.update(UNREAD)
                return
            }
        for (name in names) {
            val file = directory.resolve(name)
            val facts = seen(file, false)
            if (facts == null) {
                digest.update("$name\n".toByteArray())
                continue
            }
            note(facts)
            digest.update("$name${if (facts.directory) "/" else ""}\u0000${facts.named}\n".toByteArray())
            if (facts.directory) {
                list(file)
            }
        }
        digest.update(END)
    }

    private fun note(facts: Seen) {
        if (facts.changed == null) {
            untimed = true
        } else {
            latest = maxOf(latest, facts.changed)
        }
    }
}

private fun seen(file: Path, root: Boolean): Seen? {
    val options = if (root) emptyArray() else arrayOf(LinkOption.NOFOLLOW_LINKS)
    try {
        val facts =
            try {
                Files.readAttributes(file, SEEN, *options)
            } catch (_: UnsupportedOperationException) {
                return untimed(file, options)
            } catch (_: IllegalArgumentException) {
                return untimed(file, options)
            }
        val modified = (facts.getValue("lastModifiedTime") as FileTime).to(TimeUnit.NANOSECONDS)
        val changed = (facts.getValue("ctime") as FileTime).to(TimeUnit.NANOSECONDS)
        val directory = facts.getValue("isDirectory") as Boolean
        val size = if (directory) 0 else facts.getValue("size")
        return Seen(directory, listOf(facts["dev"], facts["ino"], size, modified, changed).joinToString(":"), changed)
    } catch (_: IOException) {
        return null
    }
}

private fun untimed(file: Path, options: Array<LinkOption>): Seen {
    val facts = Files.readAttributes(file, BasicFileAttributes::class.java, *options)
    val size = if (facts.isDirectory) 0 else facts.size()
    return Seen(facts.isDirectory, "$size:${facts.lastModifiedTime().to(TimeUnit.NANOSECONDS)}", null)
}

private val SETTLED = Duration.ofSeconds(2)

private const val MISSING = -1L
private const val SEEN = "unix:dev,ino,size,lastModifiedTime,ctime,isDirectory"
private val UNREAD = "?\n".toByteArray()
private val END = "\u0000\n".toByteArray()
