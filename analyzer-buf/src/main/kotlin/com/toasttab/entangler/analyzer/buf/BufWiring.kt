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

package com.toasttab.entangler.analyzer.buf

import com.toasttab.entangler.analyzer.api.ProjectWiring
import com.toasttab.entangler.analyzer.api.SectionParser
import com.toasttab.entangler.analyzer.api.Sharing
import com.toasttab.entangler.analyzer.api.bool
import com.toasttab.entangler.analyzer.api.list
import com.toasttab.entangler.analyzer.api.str
import kotlinx.serialization.json.JsonObject

class BufModule(
    val dir: String,
    val name: String,
    val linted: Boolean
)

class BufWiring(
    val dir: String,
    val exe: String?,
    val config: String?,
    val configHash: String?,
    val formats: Boolean,
    val workspaceFile: Boolean,
    val modules: List<BufModule>,
    val workspace: String?,
    val unable: String?,
) {
    /**
     * Returns the directory the build lints for the protobuf file at [relPath]. In a workspace, this is the containing module with the
     * protobuf plugin. Otherwise it's the project directory. Returns null for other files or paths outside the linted directories.
     */
    fun holder(relPath: String): String? {
        if (!relPath.endsWith(PROTO)) {
            return null
        }
        val directories = if (workspace == null) listOf(dir) else modules.filter { it.linted }.map { it.dir }
        return directories.firstOrNull { it.isEmpty() || relPath.startsWith("$it/") }
    }
}

private const val PROTO = ".proto"

internal val ProjectWiring.buf: BufWiring?
    get() = section(BufSections.id) as BufWiring?

internal object BufSections : SectionParser {
    override val id: String = "buf"

    override fun project(section: JsonObject, sharing: Sharing): BufWiring =
        BufWiring(
            dir = sharing.text(section.str("dir").orEmpty()),
            exe = section.str("exe"),
            config = section.str("config"),
            configHash = section.str("configHash"),
            formats = section.bool("format"),
            workspaceFile = section.bool("workspaceFile"),
            modules = section.list("modules").filterIsInstance<JsonObject>().map {
                BufModule(sharing.text(it.str("dir").orEmpty()), sharing.text(it.str("name").orEmpty()), it.bool("linted"))
            },
            workspace = section.str("workspace"),
            unable = section.str("unable"),
        )
}
