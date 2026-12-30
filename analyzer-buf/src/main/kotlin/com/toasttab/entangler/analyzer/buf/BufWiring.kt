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
import com.toasttab.entangler.analyzer.api.reported
import com.toasttab.entangler.serialization.SkippedByGeneratedSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * A directory in the project's buf workspace, with checkout-relative path [dir] and workspace name
 * [name].
 *
 * @property linted whether the project's lint task checks the directory itself instead of using it only
 *     for imports
 */
class BufModule(
    val dir: String,
    val name: String,
    val linted: Boolean
)

/**
 * The project's buf settings from the Gradle buf plugin.
 *
 * @property dir the project directory relative to the checkout
 * @property exe the buf executable Gradle downloaded
 * @property config the configuration file path, relative to the checkout or absolute if Gradle downloaded it, or null if the build
 *     uses buf's defaults
 * @property configHash the hash of [config]'s contents at sync time
 * @property formats whether the build also checks formatting with buf
 * @property workspaceFile whether the project directory contains a workspace file for buf to discover on its own
 * @property modules the directories in the workspace the buf plugin creates when the project uses the protobuf plugin, or an empty
 *     list otherwise
 * @property workspace the `buf.yaml` the buf plugin writes for that workspace, or null without the protobuf plugin
 * @property unable the reason sync couldn't read the build's buf settings, or null on success
 */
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

    override fun project(section: JsonObject, sharing: Sharing): BufWiring {
        val report = section.reported<BufReport>()
        return BufWiring(
            dir = sharing.text(report.dir),
            exe = report.exe,
            config = report.config,
            configHash = report.configHash,
            formats = report.format,
            workspaceFile = report.workspaceFile,
            modules = report.modules.map { BufModule(sharing.text(it.dir), sharing.text(it.name), it.linted) },
            workspace = report.workspace,
            unable = report.unable,
        )
    }
}

@Serializable
private class BufReport @SkippedByGeneratedSerializer constructor() {
    val dir: String = ""
    val exe: String? = null
    val config: String? = null
    val configHash: String? = null
    val format: Boolean = false
    val workspaceFile: Boolean = false
    val modules: List<BufModuleReport> = emptyList()
    val workspace: String? = null
    val unable: String? = null
}

@Serializable
private class BufModuleReport @SkippedByGeneratedSerializer constructor() {
    val dir: String = ""
    val name: String = ""
    val linted: Boolean = false
}
