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

package com.toasttab.entangler.incremental

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.writeText

class SuspectsTest {
    private val directory = Files.createTempDirectory("suspects").resolve("asked")
    private val build = Path.of("/a/checkout")
    private val other = Path.of("/another/checkout")

    @Test
    fun `each build's count starts at zero, increments by one and survives a restart`() {
        val suspects = Suspects(directory)
        val before = suspects.of(build)

        suspects.raise(build)
        suspects.raise(build)

        assertThat(before).isEqualTo(0)
        assertThat(suspects.of(build)).isEqualTo(2)
        assertThat(suspects.of(other)).isEqualTo(0)
        assertThat(Suspects(directory).of(build)).isEqualTo(2)
        assertThat(Suspects(directory).of(other)).isEqualTo(0)
    }

    @Test
    fun `completed requests leave the count unchanged and requests interrupted by shutdown count once`() {
        val suspects = Suspects(directory)
        suspects.asking(build, true)
        suspects.asking(build, false)
        val ended = Suspects(directory).of(build)

        suspects.asking(build, true)
        val later = Suspects(directory)

        assertThat(ended).isEqualTo(0)
        assertThat(later.of(build)).isEqualTo(1)
        assertThat(later.of(build)).isEqualTo(1)
        assertThat(Suspects(directory).of(build)).isEqualTo(1)
        assertThat(suspects.of(build)).isEqualTo(1)
    }

    @Test
    fun `unreadable counts default to zero and unwritable counts still increment locally`() {
        val suspects = Suspects(directory)
        suspects.raise(build)
        directory.listDirectoryEntries().single().writeText("not a number")
        val blocked = Files.createTempFile("suspects", "file")
        val unwritable = Suspects(blocked.resolve("asked"))

        unwritable.asking(build, true)
        unwritable.raise(build)

        assertThat(Suspects(directory).of(build)).isEqualTo(0)
        assertThat(unwritable.of(build)).isEqualTo(1)
        assertThat(Suspects(blocked.resolve("asked")).of(build)).isEqualTo(0)
        assertThat(directory.createDirectories().listDirectoryEntries()).hasSize(1)
    }
}
