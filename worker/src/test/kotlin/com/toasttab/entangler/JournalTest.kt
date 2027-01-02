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
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.name
import kotlin.io.path.readText

private const val BEYOND_THE_LIMIT = 64L * 1024 * 1024 + 1

class JournalTest(
    @TempDir temporary: Path
) {
    private val directory = temporary.resolve("journal").createDirectories().resolve("logs")
    private val journal = Journal(directory, "events")

    @Test
    fun `appends to a single journal file while it stays small`() {
        journal.append("one")
        journal.append("two")

        assertThat(journal.file.readText()).isEqualTo("one\ntwo\n")
        assertThat(journal.files()).containsExactly(journal.file)
    }

    @Test
    fun `rotates an oversized journal and writes the next line to a new file`() {
        journal.append("old")
        RandomAccessFile(journal.file.toFile(), "rw").use { it.setLength(BEYOND_THE_LIMIT) }

        journal.append("new")

        assertThat(journal.file.readText()).isEqualTo("new\n")
        assertThat(journal.files().map { it.name }).containsExactly("events.1.jsonl", "events.jsonl").inOrder()
        assertThat(Files.size(journal.files().first())).isEqualTo(BEYOND_THE_LIMIT)
    }
}
