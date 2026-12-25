package com.toasttab.entangler

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Instant

internal class WorkerLog(
    private val file: Path
) {
    fun line(message: String) {
        Files.writeString(file, "${Instant.now()} $message\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    }

    fun failure(where: String, failure: Throwable) {
        val cause = generateSequence(failure) { it.cause }.last()
        line("error in $where: $failure; cause: $cause; at ${cause.stackTrace.take(FRAMES).joinToString(" < ")}")
    }
}

private const val FRAMES = 6
