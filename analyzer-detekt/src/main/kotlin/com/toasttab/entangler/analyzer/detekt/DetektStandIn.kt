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

package com.toasttab.entangler.analyzer.detekt

import com.toasttab.entangler.analyzer.api.Lister
import com.toasttab.entangler.analyzer.api.ProjectWiring
import com.toasttab.entangler.analyzer.api.Reported
import com.toasttab.entangler.analyzer.api.ResolvedTool
import com.toasttab.entangler.analyzer.api.StandIn
import com.toasttab.entangler.analyzer.api.Synced
import com.toasttab.entangler.analyzer.api.Tooling
import com.toasttab.entangler.analyzer.api.Unread
import com.toasttab.entangler.analyzer.api.Versioned
import com.toasttab.entangler.analyzer.api.builtFrom

internal class DetektStandIn(
    private val typed: Boolean
) : StandIn {
    override val also = COMPILED.takeIf { typed }

    override fun able(project: ProjectWiring): Boolean =
        project.detekt?.alike(typed) != false && (!typed || project.compile != null)

    override fun unread(reported: Reported): Unread =
        Unread(
            Unread.files(
                reported.projects.flatMap { project ->
                    project.detekt
                        ?.let { detekt ->
                            (if (typed) detekt.typed else detekt.plain).flatMap { it.configs + listOfNotNull(it.baseline) } +
                                detekt.plugins.mapNotNull(::builtFrom)
                        }
                        .orEmpty()
                }
            )
        )

    override fun baselined(line: String): List<String> =
        BASELINED.findAll(line).map { it.groupValues[1] }.toList()
}

internal object DetektTooling : Tooling {
    override fun tools(project: ProjectWiring): List<ResolvedTool> =
        project.detekt
            ?.let { detekt ->
                listOfNotNull(
                    ResolvedTool(DETEKT, detekt.version, detekt.classpath, detekt.unable),
                    detekt.pluginClasspath.takeIf { it.isNotEmpty() }?.let { ResolvedTool(RULES, null, it, null) },
                )
            }
            .orEmpty()

    override fun artifacts(reported: Reported): List<String> =
        reported.projects.flatMap { it.detekt?.plugins.orEmpty() }

    override fun listing(wiring: Synced, relPath: String): Lister? =
        listOf(false, true).firstNotNullOfOrNull { wiring.listing(relPath, it) }

    override fun versions(reported: Reported): List<Versioned> =
        reported.projects.flatMap { project ->
            listOfNotNull(project.detekt?.version?.let { Versioned(DETEKT, GROUPS, it) }) +
                project.detekt?.plugins.orEmpty().mapNotNull(::composeDetektVersion).map { Versioned(COMPOSE, COMPOSE_GROUPS, it) }
        }
}

internal fun composeDetektVersion(coordinate: String): String? =
    coordinate.removePrefix(COMPOSE_MODULE).takeIf { it != coordinate }

private const val RULES = "detekt rules"
private val GROUPS = listOf("dev.detekt")
private const val COMPOSE = "compose-detekt"
private val COMPOSE_GROUPS = listOf("io.nlopez.compose.rules")
private const val COMPOSE_MODULE = "io.nlopez.compose.rules:detekt:"
private val BASELINED = Regex("""<ID>[^:<]+:([^:<]+):""")

private const val COMPILED =
    "Compiler errors in the Kotlin files you change are reported the same way, so compile through Gradle only to check other " +
        "files that use what you changed."
