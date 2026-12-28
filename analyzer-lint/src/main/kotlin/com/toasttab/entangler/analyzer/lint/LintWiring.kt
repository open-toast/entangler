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
import com.toasttab.entangler.analyzer.api.SectionParser
import com.toasttab.entangler.analyzer.api.Sharing
import com.toasttab.entangler.analyzer.api.bool
import com.toasttab.entangler.analyzer.api.obj
import com.toasttab.entangler.analyzer.api.str
import com.toasttab.entangler.analyzer.api.strings
import kotlinx.serialization.json.JsonObject

/**
 * Android lint configuration for a project.
 *
 * @property agp the Android Gradle plugin version, which determines the lint version unless [version] overrides it
 * @property variants the variants analyzed by each task that runs only lint, keyed by task name
 * @property groovy the jars from Gradle's Groovy runtime that lint uses to read Groovy build scripts
 * @property classpath the jars Gradle resolved for the Android Gradle plugin to run lint
 * @property unable the reason Gradle couldn't resolve those jars, or null if resolution succeeded
 * @property dependencies whether lint analyzes project dependencies as part of this project
 */
class LintWiring(
    val agp: String?,
    val version: String?,
    val checks: List<String>,
    val config: String?,
    val baseline: String?,
    val variants: Map<String, List<String>>,
    val groovy: List<String>,
    val classpath: List<String>,
    val unable: String?,
    val dependencies: Boolean,
)

internal val ProjectWiring.lint: LintWiring?
    get() = section(LintSections.id) as LintWiring?

internal object LintSections : SectionParser {
    override val id: String = "lint"

    override fun project(section: JsonObject, sharing: Sharing): LintWiring =
        LintWiring(
            agp = section.str("agp")?.let(sharing::text),
            version = section.str("version")?.let(sharing::text),
            checks = sharing.texts(section.strings("checks")),
            config = section.str("config")?.let(sharing::text),
            baseline = section.str("baseline")?.let(sharing::text),
            variants = section.obj("variants")?.let { reported ->
                reported.keys.associateWith { sharing.texts(reported.strings(it)) }
            }.orEmpty(),
            groovy = sharing.texts(section.strings("groovy")),
            classpath = sharing.jars(section.strings("classpath")),
            unable = section.str("unable"),
            dependencies = section.bool("dependencies"),
        )
}
