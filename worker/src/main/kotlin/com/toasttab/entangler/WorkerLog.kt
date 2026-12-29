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

package com.toasttab.entangler

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.InstantSource

internal class WorkerLog(
    private val file: Path,
    private val clock: InstantSource
) {
    fun line(message: String) {
        Files.writeString(file, "${clock.instant()} $message\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    }

    fun failure(where: String, failure: Throwable) {
        val cause = generateSequence(failure) { it.cause }.last()
        line("error in $where: $failure; cause: $cause; at ${cause.stackTrace.take(FRAMES).joinToString(" < ")}")
    }
}

private const val FRAMES = 6
