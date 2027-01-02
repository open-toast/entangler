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

import com.toasttab.entangler.workspace.catalogVersions
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.State
import org.openjdk.jmh.annotations.TearDown
import java.nio.file.Files
import kotlin.io.path.deleteIfExists
import kotlin.io.path.writeText

private const val VERSIONS = 510
private const val LIBRARIES = 700
private const val PLUGINS = 10

@State(Scope.Benchmark)
class CatalogBenchmark {
    @Suppress("ForbiddenMethodCall/systemTemp")
    private val catalog =
        Files.createTempFile("catalog", ".toml").also { file ->
            file.writeText(
                buildString {
                    append("[versions]\n")
                    repeat(VERSIONS) { append("tool-$it = \"1.$it.0\" # where tool $it is published\n") }
                    append("\n[libraries]\n")
                    repeat(LIBRARIES) {
                        append("library-$it = { module = \"com.example:library-$it\", version.ref = \"tool-${it % VERSIONS}\" }\n")
                    }
                    append("\n[plugins]\n")
                    repeat(PLUGINS) { append("plugin-$it = { id = \"com.example.plugin-$it\", version.ref = \"tool-$it\" }\n") }
                }
            )
        }

    @TearDown
    fun delete() {
        catalog.deleteIfExists()
    }

    @Benchmark
    fun versions(): Int =
        catalogVersions(catalog).size
}
