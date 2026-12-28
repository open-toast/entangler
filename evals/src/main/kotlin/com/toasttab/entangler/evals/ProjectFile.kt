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

package com.toasttab.entangler.evals

import com.toasttab.entangler.client.child
import com.toasttab.entangler.client.has
import com.toasttab.entangler.client.items
import com.toasttab.entangler.client.need
import com.toasttab.entangler.client.refusal
import com.toasttab.entangler.client.text
import com.toasttab.entangler.client.texts
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.nio.file.Path

internal class ProjectFile(
    val file: Path,
    private val home: String
) {
    private val directory = file.toAbsolutePath().parent
    val settings: JsonObject = parsed(file).jsonObject
    val base: String = settings.need("base")

    val variable: Path = path(settings.text("var") ?: "var")
    val results: Path = variable.resolve("results.jsonl")
    val grades: Path = variable.resolve("grades.jsonl")
    val quality: Path = variable.resolve(QUALITY)
    val runs: Path = variable.resolve("runs")
    val tasks: List<JsonObject> = parsed(path(settings.need("tasks"))).jsonArray.map { it.jsonObject }

    val closing: String = "\n\n" + settings.need("closing")

    val streams: Map<String, JsonObject> = settings.items("streams").map { it.jsonObject }.associateBy { it.need("name") }

    fun path(value: String): Path =
        real(directory.resolve(expand(value, home)))

    fun worktree(stream: JsonObject): Path =
        real(Path.of(expand(stream.need("worktree"), home)))

    fun stream(name: String): JsonObject =
        streams[name] ?: throw refusal("$file has no stream named $name")

    fun gradleHomes(): List<Path> =
        streams.values.mapNotNull { it.text("gradle_home") }.map { path(it) }

    fun gradle(stream: JsonObject): Map<String, String> =
        stream.text("gradle_home")?.let {
            mapOf("GRADLE_USER_HOME" to path(it).toString(), "GRADLE_RO_DEP_CACHE" to path(settings.need("dependency_cache")).toString())
        }.orEmpty()

    fun checks(task: JsonObject): List<Pair<String, List<String>>> {
        val named = settings.child("checks").keys.map { name ->
            name to
                task.texts("modules").map { module(settings.child("checks").need(name), it) }
        }
        val callers = settings.text("callers_compile")?.takeIf { it.isNotEmpty() } ?: return named
        return named + ("callers_compile" to task.texts("compile").map { module(callers, it) })
    }

    fun harness(stream: JsonObject): Harness =
        Harness(
            stream.need("harness"),
            stream.text("command"),
            settings["goal"] == null || settings.has("goal"),
            (settings["session_cap"] as? JsonPrimitive)?.content ?: DEFAULT_SESSION_CAP,
        )
}

private fun module(form: String, module: String): String =
    form.replace("{module}", module)

private const val DEFAULT_SESSION_CAP = "40"
