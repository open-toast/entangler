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

package com.toasttab.entangler.gradleagent

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

internal class Record(
    private val file: String?,
    private val pid: Long
) {
    @Synchronized
    fun note(line: String) {
        if (file.isNullOrEmpty()) {
            return
        }
        try {
            val path = Path.of(file)
            val grown = Files.exists(path) && Files.size(path) > RECORD_LIMIT
            val how = if (grown) StandardOpenOption.TRUNCATE_EXISTING else StandardOpenOption.APPEND
            Files.writeString(path, "$pid $line\n", StandardOpenOption.CREATE, how)
        } catch (ignored: Throwable) {
            return
        }
    }
}

internal const val RECORD_LIMIT = 64L * 1024
