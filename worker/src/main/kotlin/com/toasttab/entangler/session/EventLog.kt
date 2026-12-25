package com.toasttab.entangler.session

import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.io.path.createDirectories
import kotlin.io.path.exists

internal class EventLog(
    private val directory: Path
) {
    val file: Path = directory.resolve("events.jsonl")
    private val appending = ReentrantLock()

    fun append(entry: JsonObject) {
        appending.withLock {
            directory.createDirectories()
            if (file.exists() && Files.size(file) > ROTATE_BYTES) {
                Files.move(file, directory.resolve("events.1.jsonl"), StandardCopyOption.REPLACE_EXISTING)
            }
            Files.writeString(file, "$entry\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
        }
    }
}

private const val ROTATE_BYTES = 64L * 1024 * 1024
