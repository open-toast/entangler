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

package com.toasttab.entangler.analyzer.spotless.sync

import com.toasttab.entangler.sync.Entry
import com.toasttab.entangler.sync.ProjectReader
import com.toasttab.entangler.sync.Section
import com.toasttab.entangler.sync.SectionReader
import com.toasttab.entangler.sync.TaskGraph
import com.toasttab.entangler.sync.entry
import com.toasttab.entangler.sync.field
import com.toasttab.entangler.sync.read
import com.toasttab.entangler.sync.readOrNull
import com.toasttab.entangler.sync.sha256
import com.toasttab.entangler.sync.trees
import groovy.json.JsonOutput
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.ObjectOutputStream
import java.io.OutputStream
import java.net.URLClassLoader
import java.util.Base64
import java.util.SortedSet

private const val MARK = "/@entangler-checkout@"
private const val STATE_ID_LENGTH = 16

private const val ANY = "*"
private val SPOTLESS_JAR = Regex("(spotless|durian)-.*\\.jar")

/** A reader for the project's Spotless formats, their steps and the libraries those steps use. */
class SpotlessReader : SectionReader {
    override val id: String = "spotless"
    override val owns: List<String> = listOf("com.diffplug.")

    override fun read(reader: ProjectReader): Section? {
        val states = linkedMapOf<String, String>()
        val spotless = reader.spotless(states) ?: return null
        return object : Section {
            override val shared: Map<String, String> = states

            override fun entry(graph: TaskGraph): Entry =
                spotless
        }
    }
}

private fun ProjectReader.spotless(states: MutableMap<String, String>): Entry? {
    val spotless = project.extensions.findByName("spotless") ?: return null
    val roots = listOf(checkout, root).distinct()
    val lib = sortedSetOf<String>()
    val formats =
        (spotless.field("formats") as Map<*, *>?).orEmpty().map { (name, format) ->
            val base = "spotless${(checkNotNull(name) as String).replaceFirstChar(Char::uppercaseChar)}"
            val entry = entry("name" to name)
            try {
                val steps = task(base).read<Any>("stepsInternalRoundtrip").read<List<Any>>("steps")
                lib += libraries(steps.firstOrNull()?.javaClass?.classLoader)
                entry["steps"] = steps.map { step -> entry("name" to step.read<String>("name"), "state" to frozen(step, roots, states)) }
                listOf(base, "${base}Check", "${base}Apply").filter(types::containsKey).forEach { analysis[it] = "spotless" }
            } catch (failure: Exception) {
                entry["unable"] = unable(failure)
            }
            entry["ending"] = (checkNotNull(format).field("lineEndings") ?: spotless.read<Any>("lineEndings")).toString()
            entry["encoding"] = (format.field("encoding") ?: spotless.read<Any>("encoding")).toString()
            val targets = trees(format.field("target"))
            val excluded = trees(format.field("targetExclude"))
            if ((targets + excluded).any { it["inexact"] == true }) {
                entry.putIfAbsent("unable", "what it covers is narrowed by more than patterns tell")
            }
            entry["targets"] = targets
            entry["excluded"] = excluded
            format.readOrNull<String>("ratchetFrom")?.let { entry["ratchet"] = it }
            entry["suppressed"] = (format.field("lintSuppressions") as List<*>?).orEmpty().filterNotNull().map(::suppression)
            entry
        }
    return entry("lib" to lib.toList(), "formats" to formats)
}

private fun ProjectReader.suppression(held: Any): Entry {
    val path = held.read<String>("path")
    val inside = if (path == ANY) path else rel(File(project.projectDir, path))
    return entry("path" to inside, "step" to held.read<String>("step"), "code" to held.read<String>("shortCode"))
}

private fun ProjectReader.libraries(loader: ClassLoader?): List<String> =
    generateSequence(loader) { it.parent }
        .flatMap { (it as? URLClassLoader)?.urLs.orEmpty().asSequence() }
        .map { File(it.toURI()) }
        .filter { SPOTLESS_JAR.matches(it.name) }
        .map(::rel)
        .toList()

private fun frozen(step: Any, roots: List<String>, states: MutableMap<String, String>): String {
    val bytes = ByteArrayOutputStream()
    val freezer = Freezer(bytes, roots)
    freezer.use { it.writeObject(step) }
    val id = sha256(bytes.toByteArray()).take(STATE_ID_LENGTH)
    states[id] =
        JsonOutput.toJson(
            entry(
                "bytes" to Base64.getEncoder().encodeToString(bytes.toByteArray()),
                "local" to freezer.local.toList(),
                "fetched" to freezer.fetched.toList()
            )
        )
    return id
}

internal class Freezer(
    out: OutputStream,
    private val roots: List<String>
) : ObjectOutputStream(out) {
    val local: SortedSet<String> = sortedSetOf()

    val fetched: SortedSet<String> = sortedSetOf()

    init {
        enableReplaceObject(true)
    }

    override fun replaceObject(held: Any?): Any? {
        when (held) {
            is File -> {
                val inside = inside(held.absolutePath)
                if (inside != null) {
                    local += inside
                    return File(marked(inside))
                }
                if (held.isAbsolute) {
                    fetched += held.path
                }
            }

            is String -> {
                val inside = inside(held)
                if (inside != null) {
                    local += inside
                    return marked(inside)
                }
                if (held.startsWith(File.separator) && File(held).isFile) {
                    fetched += held
                }
            }
        }
        return held
    }

    private fun inside(path: String): String? {
        val root = roots.firstOrNull { path == it || path.startsWith(it + File.separator) } ?: return null
        return if (path == root) "" else path.substring(root.length + 1)
    }

    private fun marked(inside: String): String =
        if (inside.isEmpty()) MARK else MARK + File.separator + inside
}
