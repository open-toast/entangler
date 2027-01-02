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
import com.toasttab.entangler.workspace.SyncEntry
import com.toasttab.entangler.workspace.SyncLog
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.readLines

class SyncLogTest(
    @TempDir temporary: Path
) {
    private val directory = temporary.resolve("sync-log").createDirectories()
    private val journal = Journal(directory, "syncs")
    private var time = Instant.parse("2026-01-01T00:00:00Z")
    private val log = SyncLog(journal) { time }

    @Test
    fun `logs one line per sync`() {
        log.line(SyncEntry(build = ".", outcome = "stored"))
        log.line(SyncEntry(build = "tools", outcome = "failed"))

        assertThat(journal.file.readLines().map { it.substringAfter("\"build\":").substringBefore(',') })
            .containsExactly("\".\"", "\"tools\"")
            .inOrder()
    }

    @Test
    fun `silently drops unwritable log lines and includes the count in the next successful write`() {
        journal.file.createDirectories()

        log.line(SyncEntry(build = "first"))
        time += Duration.ofMinutes(1)
        log.line(SyncEntry(build = "second"))
        journal.file.deleteExisting()
        time += Duration.ofMinutes(1)
        log.line(SyncEntry(build = "third"))
        log.line(SyncEntry(build = "fourth"))
        val lines = journal.file.readLines()

        assertThat(lines).hasSize(3)
        assertThat(lines.first()).startsWith("""{"unwritten":2,"since":"2026-01-01T00:00:00Z","why":"java.""")
        assertThat(lines.drop(1).map { it.substringAfter("\"build\":").substringBefore(',') })
            .containsExactly("\"third\"", "\"fourth\"")
            .inOrder()
    }
}
