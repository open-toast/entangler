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
import java.nio.file.Path
import java.time.Duration

/**
 * A Git command that failed to start, timed out or failed while answering an analyzer's query.
 *
 * @property why a sentence describing what went wrong
 */
class Unanswered(
    val why: String,
    cause: Throwable? = null,
) : RuntimeException(why, cause)

/**
 * Runs Git with [arguments] in the checkout at [root], passes [input] to standard input and returns the output as
 * UTF-8. Returns null if Git uses exit code [no] to indicate a negative answer.
 *
 * @throws Unanswered if Git fails to start, takes longer than 10 seconds or exits with a nonzero code other than [no]
 */
fun Processes.answered(root: Path, arguments: List<String>, input: ByteArray = NO_INPUT, no: Int? = null): String? {
    val asked = arguments.first()
    val ran =
        try {
            run(listOf("git", "-C", root.toString(), "--no-optional-locks") + arguments, root, input, GIT_LIMIT)
        } catch (failure: IOException) {
            throw Unanswered("git $asked could not be started (${failure.message})", failure)
        }
    return when (ran.exit) {
        0 -> ran.output.toString(Charsets.UTF_8)
        no -> null
        TIMED_OUT -> throw Unanswered("git $asked had not ended after ${GIT_LIMIT.toSeconds()} seconds")
        else -> throw Unanswered("git $asked failed with exit ${ran.exit}${aside(ran.errors)}")
    }
}

/**
 * Returns a plan that reports [note] when Git fails to answer. The run leaves the result undecided so the file will
 * be planned again.
 */
fun unanswered(note: String): Plan.Run =
    Plan.Run("unanswered", null) { Verdict(Outcome.FAILED, emptyList(), note, unsettled = true, unanswered = true) }

private fun aside(errors: String): String =
    errors.lineSequence().first().trim().let { if (it.isEmpty()) "" else " ($it)" }

private val GIT_LIMIT = Duration.ofSeconds(10)
private val NO_INPUT = ByteArray(0)
