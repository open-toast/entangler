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

import com.toasttab.entangler.analyzer.api.ClassListing
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.State
import org.openjdk.jmh.annotations.TearDown
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private const val PACKAGES = 200
private const val CLASSES_IN_PACKAGE = 20
private const val SMALL_PACKAGES = 20
private val COMPILED: Instant = Instant.parse("2026-01-01T00:00:00Z")
private val LONG_AFTER: Instant = COMPILED.plusSeconds(60)

@State(Scope.Benchmark)
class ClassDirectoriesBenchmark {
    @Suppress("ForbiddenMethodCall/systemTemp")
    private val directory = Files.createTempDirectory("class-directories")
    private val large = listOf(compiled("large", PACKAGES))
    private val small = listOf(compiled("small", SMALL_PACKAGES))
    private val listedLarge = ClassListing.of(large, LONG_AFTER)
    private val listedSmall = ClassListing.of(small, LONG_AFTER)
    private val file = large.first().resolve("com/example/feature0/Declared0.class")

    private fun compiled(name: String, packages: Int): Path {
        val classes = directory.resolve(name)
        repeat(packages) { index ->
            val nested = classes.resolve("com/example/feature$index").createDirectories()
            repeat(CLASSES_IN_PACKAGE) { nested.resolve("Declared$it.class").writeText("class $it") }
        }
        Files.walk(classes).use { files -> files.forEach { Files.setLastModifiedTime(it, FileTime.from(COMPILED)) } }
        return classes
    }

    @TearDown
    fun delete() {
        directory.toFile().deleteRecursively()
    }

    @Benchmark
    fun listingOfFourThousandClasses(): ClassListing =
        ClassListing.of(large, LONG_AFTER)

    @Benchmark
    fun listingOfFourHundredClasses(): ClassListing =
        ClassListing.of(small, LONG_AFTER)

    @Benchmark
    fun currentAmongFourThousandClasses(): Boolean =
        listedLarge.current()

    @Benchmark
    fun currentAmongFourHundredClasses(): Boolean =
        listedSmall.current()

    @Benchmark
    fun attributesOfOneFile(): FileTime =
        Files.getLastModifiedTime(file)
}
