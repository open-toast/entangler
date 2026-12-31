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
import java.time.Instant
import java.time.InstantSource

/**
 * On Linux, a write just after a system clock reading can have an earlier timestamp. Read the time from [file] because the
 * file system clock can lag by a tick.
 */
internal class FileClock(
    private val file: Path
) : InstantSource {
    override fun instant(): Instant {
        Files.write(file, MARK)
        return Files.getLastModifiedTime(file).toInstant()
    }
}

private val MARK = byteArrayOf(0)
