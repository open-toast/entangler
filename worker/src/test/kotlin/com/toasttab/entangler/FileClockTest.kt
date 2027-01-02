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

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

class FileClockTest(
    @TempDir temporary: Path
) {
    private val directory = temporary.resolve("clock").createDirectories()
    private val clock = FileClock(directory.resolve("stamp"))

    @Test
    fun `file modification time falls between the two clock readings inclusive`() {
        val early = mutableListOf<Int>()
        val late = mutableListOf<Int>()

        repeat(ROUNDS) { round ->
            val before = clock.instant()
            val file = directory.resolve("file$round").also { it.writeText("modified") }
            val after = clock.instant()
            val stamped = Files.getLastModifiedTime(file).toInstant()
            if (stamped < before) {
                early += round
            }
            if (stamped > after) {
                late += round
            }
        }

        assertThat(early).isEmpty()
        assertThat(late).isEmpty()
    }
}

private const val ROUNDS = 500
