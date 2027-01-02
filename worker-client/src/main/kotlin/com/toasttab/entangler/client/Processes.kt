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

package com.toasttab.entangler.client

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.io.path.deleteIfExists
import kotlin.io.path.readText

/** A process's exit [status], standard output [output] and standard error [errors]. */
data class Ran(
    val status: Int,
    val output: String,
    val errors: String,
)

/** An exception raised when a command exceeds its time limit and is terminated. Includes the command's [output] when available. */
class TimedOut(
    message: String,
    val output: String,
    internal val ended: ProcessHandle,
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
): Ran =
    run(command, directory, limit, input, environment, merged) { process, time -> process.waitFor(time.toMillis(), TimeUnit.MILLISECONDS) }

internal fun run(
    command: List<String>,
    directory: Path?,
    limit: Duration?,
    input: String,
    environment: Map<String, String>?,
    merged: Boolean,
    within: (Process, Duration) -> Boolean,
): Ran {
    @Suppress("ForbiddenMethodCall/systemTemp")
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
        val apart =
            if (file == null) {
                listOf(process.inputStream, process.errorStream).map { CompletableFuture.supplyAsync { it.readAllBytes().decodeToString() } }
            } else {
                null
            }
        try {
            process.outputStream.use { it.write(input.toByteArray()) }
        } catch (_: IOException) {
        }
        if (limit == null) {
            process.waitFor()
        } else if (!within(process, limit)) {
            process.destroyForcibly()
            throw TimedOut("${command.first()} did not end within $limit", file?.readText().orEmpty(), process.toHandle())
        }
        val (output, errors) = apart?.map { it.get() } ?: listOf(file?.readText().orEmpty(), "")
        return Ran(process.exitValue(), output, errors)
    } finally {
        file?.deleteIfExists()
    }
}

/** Returns standard output on success. Throws an exception naming [command] if the exit status was nonzero. */
fun Ran.orFail(command: List<String>): String {
    check(status == 0) { "${command.joinToString(" ")} ended with $status:\n$errors" }
    return output
}
