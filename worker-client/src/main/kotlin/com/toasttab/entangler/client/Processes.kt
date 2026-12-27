package com.toasttab.entangler.client

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.io.path.deleteIfExists
import kotlin.io.path.readText

data class Ran(
    val status: Int,
    val output: String,
    val errors: String,
)

/** An exception raised when a command exceeds its time limit and is terminated. Includes the command's [output] when available. */
class TimedOut(
    message: String,
    val output: String
) : IllegalStateException(message)

/**
 * Runs [command] in [directory] and waits for it to exit. The default directory is this process's working directory. The
 * command receives only [input] on standard input. The command may leave some input unread.
 *
 * The command inherits this process's environment unless [environment] is supplied, in which case it uses only those
 * variables.
 *
 * When [merged] is true, standard output and standard error go to the same file in the order written. This prevents a
 * child process that outlives the command from keeping the output pipe open.
 *
 * Throws [TimedOut] if the command runs longer than [limit].
 */
fun run(
    command: List<String>,
    directory: Path? = null,
    limit: Duration? = null,
    input: String = "",
    environment: Map<String, String>? = null,
    merged: Boolean = false,
): Ran {
    val file = if (merged) Files.createTempFile("run", ".out") else null
    try {
        val builder = ProcessBuilder(command).directory(directory?.toFile())
        if (environment != null) {
            builder.environment().clear()
            builder.environment().putAll(environment)
        }
        if (file != null) {
            builder.redirectErrorStream(true).redirectOutput(file.toFile())
        }
        val process = builder.start()
        val output = CompletableFuture.supplyAsync { process.inputStream.readAllBytes().decodeToString() }
        val errors = CompletableFuture.supplyAsync { process.errorStream.readAllBytes().decodeToString() }
        try {
            process.outputStream.use { it.write(input.toByteArray()) }
        } catch (_: IOException) {
        }
        if (limit == null) {
            process.waitFor()
        } else if (!process.waitFor(limit.toMillis(), TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            throw TimedOut("${command.first()} did not end within $limit", file?.readText().orEmpty())
        }
        return Ran(process.exitValue(), file?.readText() ?: output.get(), errors.get())
    } finally {
        file?.deleteIfExists()
    }
}

fun succeed(command: List<String>, directory: Path? = null): String {
    val ran = run(command, directory)
    check(ran.status == 0) { "${command.joinToString(" ")} ended with ${ran.status}:\n${ran.errors}" }
    return ran.output
}
