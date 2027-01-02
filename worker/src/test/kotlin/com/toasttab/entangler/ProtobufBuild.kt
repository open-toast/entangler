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

import com.toasttab.entangler.analyzer.api.ProjectWiring
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.engine.AnalyzerHost
import com.toasttab.entangler.workspace.ProjectReport
import com.toasttab.entangler.workspace.Repo
import com.toasttab.entangler.workspace.WiringReader
import com.toasttab.entangler.workspace.Worktree
import kotlinx.serialization.json.JsonObject
import org.gradle.testkit.runner.GradleRunner
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal val BUF_VERSION: String = System.getProperty("entangler.buf")

internal const val STANDARD_RULES = "version: v2\nlint:\n  use:\n    - STANDARD\n"

internal fun protobuf(name: String, message: String = "Item"): String =
    "syntax = \"proto3\";\n\npackage acme.$name.v1;\n\nmessage $message {\n  string name = 1;\n}\n"

private fun bufRepositoryAt(directory: Path): Path {
    val repository = directory.createDirectories().toRealPath()
    val exe = Path.of(System.getProperty("entangler.bufExe"))
    publish(repository, "build.buf", "buf", BUF_VERSION, exe, emptyList(), exe.name)
    val configuration = repository.resolve("buf-configuration.yaml")
    configuration.writeText(STANDARD_RULES)
    publish(repository, "com.example", "buf-configuration", "1", configuration, emptyList(), "buf-configuration-1.yaml")
    return repository
}

internal class ProtobufBuild(
    directory: Path
) {
    val base: Path = directory.createDirectories().toRealPath()

    val bufRepository: Path = bufRepositoryAt(base.resolve("buf-repository"))

    val root: Path = base.resolve("protobuf").createDirectories()

    val reported: Path = root.resolve("reported")

    init {
        val resolving =
            """
            repositories {
                maven { url = uri('$bufRepository') }
            }

            buf {
                toolVersion = '$BUF_VERSION'
            }
            """.trimIndent()
        root.resolve("settings.gradle").writeText("rootProject.name = 'protobuf'\ninclude 'service', 'local', 'schema'\n")
        root.resolve("build.gradle").writeText("// no project of its own\n")
        root.resolve("service").createDirectories().resolve("build.gradle").writeText(
            """
            plugins {
                id 'java'
                id 'com.google.protobuf'
                id 'build.buf'
                id 'com.diffplug.spotless'
            }

            $resolving

            buf {
                enforceFormat = false
            }

            dependencies {
                buf 'com.example:buf-configuration:1@yaml'
            }

            spotless {
                protobuf {
                    def exe = configurations.getByName('bufTool').singleFile
                    if (!exe.canExecute()) {
                        exe.setExecutable(true)
                    }
                    buf('$BUF_VERSION').pathToExe(exe.absolutePath)
                    target 'src/**/*.proto'
                }
            }
            """.trimIndent()
        )
        root.resolve("local").createDirectories().resolve("build.gradle").writeText(
            """
            plugins {
                id 'java'
                id 'com.google.protobuf'
                id 'build.buf'
            }

            $resolving
            """.trimIndent()
        )
        root.resolve("local/buf.yaml").writeText(STANDARD_RULES)
        root.resolve("schema").createDirectories().resolve("build.gradle").writeText(
            """
            plugins {
                id 'build.buf'
            }

            $resolving
            """.trimIndent()
        )
        root.resolve("schema/buf.yaml").writeText(STANDARD_RULES)
        root.resolve("service/src/main/proto/acme/service/v1").createDirectories().resolve("item.proto").writeText(protobuf("service"))
        root.resolve("local/src/main/proto/acme/local/v1").createDirectories().resolve("item.proto").writeText(protobuf("local"))
        root.resolve("schema/acme/schema/v1").createDirectories().resolve("item.proto").writeText(protobuf("schema"))
    }

    fun sync(): GradleRunner =
        syncOf(root, reported)

    fun project(name: String): ProjectWiring =
        WiringReader(builtIn.parsers).project("", ProjectReport.of(parseObject(reported.resolve("%$name.json").readText())!!))

    fun state(id: String): JsonObject =
        parseObject(reported.resolve("shared/spotless/$id.json").readText())!!
}

internal class ProtobufRepository(
    directory: Path
) {
    val build = ProtobufBuild(directory)
    val worktree = Worktree(SPANS, build.root, Repo(build.root, Unwatched))
    val host: AnalyzerHost

    init {
        build.sync().build()
        commitSynced(build.root)
        build.root.resolve("$EXTRACTED/acme/shared/v1").createDirectories().resolve("shared.proto").writeText(protobuf("shared", "Shared"))
        host = hostOf(build.base, worktree)
    }

    fun linked(directory: Path): Worktree =
        linkedTo(directory, build.root)

    fun target(relPath: String, content: String, checkout: Worktree = worktree): Target =
        Target(checkout, relPath, content)

    fun item(name: String): String =
        if (name == "schema") "schema/acme/schema/v1/item.proto" else "$name/src/main/proto/acme/$name/v1/item.proto"

    fun exeName(): String =
        Path.of(System.getProperty("entangler.bufExe")).name
}

internal const val EXTRACTED = "service/build/extracted-include-protos/main"
