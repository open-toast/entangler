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

import com.toasttab.entangler.analyzer.api.sha256
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal class Blocks(
    seed: () -> Long
) {
    private val seed by lazy(seed)

    fun at(time: Instant): Block {
        val index = Math.floorDiv(time.epochSecond, BLOCK.seconds)
        val tooling = sha256("$seed $index").first().digitToInt(HEX) % 2 == 0
        return Block(index, tooling, Instant.ofEpochSecond(index * BLOCK.seconds))
    }

    fun turn(block: Block): Block =
        generateSequence(at(block.ends)) { at(it.ends) }.first { it.tooling != block.tooling }
}

internal class Block(
    val index: Long,
    val tooling: Boolean,
    val began: Instant
) {
    val ends: Instant = began + BLOCK
}

internal fun seed(file: Path, fresh: () -> Long): Long =
    runCatching { file.readText().trim().toLong() }.getOrElse {
        fresh().also { made ->
            file.parent.createDirectories()
            file.writeText("$made\n")
        }
    }

internal val BLOCK: Duration = Duration.ofMinutes(30)
private const val HEX = 16
