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

import com.toasttab.entangler.analyzer.api.sha256
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.State
import org.openjdk.jmh.annotations.TearDown
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import kotlin.io.path.writeText

private const val CLASSPATH_FILES = 300
private const val CONTENT_LINES = 600

@State(Scope.Benchmark)
class DiskBenchmark {
    private val directory = Files.createTempDirectory("disk")
    private val files = List(CLASSPATH_FILES) { index -> directory.resolve("library-$index.jar").also { it.writeText("content $index") } }
    private val disk = Disk(FRESH, UNUSED, ::monotonic, Instant::now)
    private val unbelieving = Disk(Duration.ZERO, UNUSED, ::monotonic, Instant::now)
    private val content = "    val answer = compute(41) + 1\n".repeat(CONTENT_LINES)

    @TearDown
    fun delete() {
        directory.toFile().deleteRecursively()
    }

    @Benchmark
    fun stampOfClasspath(): String =
        disk.stamp(files)

    @Benchmark
    fun stampOfFileReadFromDisk(): String =
        unbelieving.stamp(files.first())

    @Benchmark
    fun stampOfDirectoryReadFromDisk(): String =
        unbelieving.stamp(directory)

    @Benchmark
    fun hashOfContent(): String =
        sha256(content)
}
