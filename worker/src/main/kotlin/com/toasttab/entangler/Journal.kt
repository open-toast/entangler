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

import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.io.path.createDirectories
import kotlin.io.path.exists

internal class Journal(
    private val directory: Path,
    name: String
) {
    val file: Path = directory.resolve("$name.jsonl")
    private val earlier = directory.resolve("$name.1.jsonl")
    private val appending = ReentrantLock()

    fun append(entry: JsonObject) {
        appending.withLock {
            directory.createDirectories()
            if (file.exists() && Files.size(file) > ROTATE_BYTES) {
                Files.move(file, earlier, StandardCopyOption.REPLACE_EXISTING)
            }
            Files.writeString(file, "$entry\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
        }
    }

    fun files(): List<Path> =
        listOf(earlier, file).filter { it.exists() }
}

private const val ROTATE_BYTES = 64L * 1024 * 1024
