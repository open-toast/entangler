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
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * A snapshot of file metadata the worker uses to check for changes without rereading the file.
 *
 * @property directory true if the path is a directory
 * @property named the file's device, inode, size, modification time and status change time. Every write updates the
 *     status change time, which programs can't set directly. If the file system omits it, the identifier uses only size
 *     and modification time and can miss changes.
 * @property changed the status change time, or null if the file system doesn't report it
 */
class Seen(
    val directory: Boolean,
    val named: String,
    val changed: Instant?
) {
    /**
     * Returns true if the file last changed more than [SETTLED] before the read started at [began]. A more recent write
     * could share the previous write's timestamp and leave [named] unchanged even if the read saw different contents.
     */
    fun settledBy(began: Instant): Boolean =
        changed?.plus(SETTLED)?.isBefore(began) == true
}

/** Returns file system metadata for [file], or null if it can't be read. Follows symbolic links unless [options] specify otherwise. */
fun seen(file: Path, vararg options: LinkOption): Seen? {
    try {
        val facts =
            try {
                Files.readAttributes(file, SEEN, *options)
            } catch (_: UnsupportedOperationException) {
                return untimed(file, options)
            }
        val modified = (facts.getValue("lastModifiedTime") as FileTime).to(TimeUnit.NANOSECONDS)
        val changed = facts.getValue("ctime") as FileTime
        val directory = facts.getValue("isDirectory") as Boolean
        val size = if (directory) 0 else facts.getValue("size")
        val named = listOf(facts["dev"], facts["ino"], size, modified, changed.to(TimeUnit.NANOSECONDS)).joinToString(":")
        return Seen(directory, named, changed.toInstant())
    } catch (_: IOException) {
        return null
    }
}

private fun untimed(file: Path, options: Array<out LinkOption>): Seen {
    val facts = Files.readAttributes(file, BasicFileAttributes::class.java, *options)
    val size = if (facts.isDirectory) 0 else facts.size()
    return Seen(facts.isDirectory, "$size:${facts.lastModifiedTime().to(TimeUnit.NANOSECONDS)}", null)
}

/** The two-second window before a read during which a file change could share a timestamp with a later change. */
val SETTLED: Duration = Duration.ofSeconds(2)

private const val SEEN = "unix:dev,ino,size,lastModifiedTime,ctime,isDirectory"
