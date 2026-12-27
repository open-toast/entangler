package com.toasttab.entangler.regression

import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

internal data class Ran(
    val status: Int,
    val output: String,
    val errors: String,
)

internal fun run(command: List<String>, directory: Path? = null, limit: Duration? = null): Ran {
    val process = ProcessBuilder(command).directory(directory?.toFile()).start()
    process.outputStream.close()
    val output = CompletableFuture.supplyAsync { process.inputStream.readAllBytes().decodeToString() }
    val errors = CompletableFuture.supplyAsync { process.errorStream.readAllBytes().decodeToString() }
    if (limit == null) {
        process.waitFor()
    } else if (!process.waitFor(limit.toMillis(), TimeUnit.MILLISECONDS)) {
        process.destroyForcibly()
        error("${command.first()} did not end within $limit")
    }
    return Ran(process.exitValue(), output.get(), errors.get())
}

internal fun succeed(command: List<String>, directory: Path? = null): String {
    val ran = run(command, directory)
    check(ran.status == 0) { "${command.joinToString(" ")} ended with ${ran.status}:\n${ran.errors}" }
    return ran.output
}
