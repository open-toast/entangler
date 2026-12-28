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

package com.toasttab.entangler.analyzer.lint

import com.toasttab.entangler.analyzer.api.ProjectWiring
import com.toasttab.entangler.analyzer.api.Reported
import com.toasttab.entangler.analyzer.api.StandIn
import com.toasttab.entangler.analyzer.api.Unread
import com.toasttab.entangler.analyzer.api.builtFrom
import com.toasttab.entangler.analyzer.api.configurations
import com.toasttab.entangler.analyzer.api.isResource
import java.nio.file.Files
import java.nio.file.Path

internal object LintStandIn : StandIn {
    override val exception =
        "lint here reads Kotlin files, a module's own build scripts and its XML resources, such as layouts, drawables and " +
            "strings.xml. After changing Java, an Android manifest or a resource file that is not XML, such as an image, run its task."

    override fun unread(reported: Reported): Unread =
        Unread(
            trees =
            Unread.files(
                reported.projects.flatMap { project ->
                    project.lint?.let { listOfNotNull(it.config, it.baseline) + it.checks.mapNotNull(::builtFrom) }.orEmpty()
                }
            ),
            kind = { file ->
                (ALSO_READS.any(file::endsWith) && file.substringAfterLast('/') !in PROJECT_SCRIPTS && !isResource(file)) ||
                    (IN_RESOURCES.containsMatchIn(file) && !file.endsWith(XML))
            }
        )

    override fun baselined(line: String): List<String> =
        BASELINED.findAll(line).map { it.groupValues[1] }.toList()

    override fun variants(project: ProjectWiring, task: String): List<String> =
        project.lint?.variants?.get(task).orEmpty()

    override fun judgesDependencies(project: ProjectWiring): Boolean =
        project.lint?.dependencies == true

    override fun leftBehind(root: Path, deleted: List<String>): List<String> =
        deleted.filter(::isResource).flatMap { configurations(root, it, Files::exists) }.distinct()
}

private val ALSO_READS = listOf(".java", XML, ".toml", ".gradle", ".gradle.kts")
private val IN_RESOURCES = Regex("""(^|/)src/[^/]+/res/[^/]+/[^/]+$""")
private val BASELINED = Regex("""file="([^"]+)"""")
