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
import com.toasttab.entangler.workspace.Sightings
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText

class SightingsTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `recognizes old or previously seen files as present at the cutoff and excludes deleted files`() {
        var now = Instant.now()
        val sightings = Sightings { now }
        val file = root.resolve("made.kts").also { it.writeText("") }
        val seen = now

        val unseen = sightings.there(file, seen)
        val later = sightings.there(file, seen.plusMillis(1))
        val old = Sightings { now }.there(file, seen.plus(Duration.ofDays(1)))
        file.deleteExisting()
        val gone = sightings.there(file, seen.plusMillis(1))
        now = seen.plusMillis(2)
        root.resolve("other.kts").writeText("")
        file.writeText("")
        val again = sightings.there(file, seen.plusMillis(1))

        assertThat(listOf(unseen, later, old, gone, again)).containsExactly(false, true, true, null, false).inOrder()
    }
}
