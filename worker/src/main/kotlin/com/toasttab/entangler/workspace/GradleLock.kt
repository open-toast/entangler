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

package com.toasttab.entangler.workspace

import java.io.DataInputStream
import java.nio.file.Path
import kotlin.io.path.inputStream

internal fun building(root: Path, alive: (Long) -> Boolean): Boolean {
    val held =
        runCatching {
            DataInputStream(root.resolve(OUTPUTS_LOCK).inputStream().buffered()).use { lock ->
                val state = lock.readByte()
                lock.skipNBytes(STATE_LENGTH)
                val holder = lock.readByte()
                lock.skipNBytes(ADDRESS_LENGTH)
                val process = lock.readUTF().toLongOrNull()
                state == LOCK_FORM && holder == LOCK_FORM && process != null && alive(process)
            }
        }
    return held.getOrDefault(false)
}

private const val OUTPUTS_LOCK = ".gradle/buildOutputCleanup/buildOutputCleanup.lock"
private const val LOCK_FORM: Byte = 3
private const val STATE_LENGTH = 16L
private const val ADDRESS_LENGTH = 12L
