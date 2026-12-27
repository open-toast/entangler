package com.toasttab.entangler

import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

@OptIn(ExperimentalPathApi::class)
internal fun sweep(scratch: Path, owned: Set<String>, age: Duration, clock: InstantSource): List<Path> {
    val before = clock.instant() - age
    val stale =
        runCatching { scratch.listDirectoryEntries() }.getOrDefault(emptyList())
            .filter { it.name !in owned && newest(it)?.isBefore(before) == true }
    return stale.filter { entry -> runCatching { entry.deleteRecursively() }.isSuccess }
}

private fun newest(entry: Path): Instant? =
    runCatching { Files.walk(entry).use { walked -> walked.map { Files.getLastModifiedTime(it).toInstant() }.toList() }.maxOrNull() }.getOrNull()
