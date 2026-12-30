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
import com.toasttab.entangler.analyzer.api.reported
import com.toasttab.entangler.serialization.SkippedByGeneratedSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Android lint configuration for a project.
 *
 * @property agp the Android Gradle plugin version, which determines the lint version unless [version] overrides it
 * @property checks the jars containing lint checks the build adds to the built-in checks. Gradle resolves jars built in the
 *     repository to paths relative to the checkout and downloaded jars to paths in its cache.
 * @property config the project's lint configuration file, or null if it has none
 * @property baseline the project's lint baseline, or null if it has none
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

    override fun project(section: JsonObject, sharing: Sharing): LintWiring {
        val report = section.reported<LintReport>()
        return LintWiring(
            agp = report.agp?.let(sharing::text),
            version = report.version?.let(sharing::text),
            checks = sharing.jars(report.checks),
            config = report.config?.let(sharing::text),
            baseline = report.baseline?.let(sharing::text),
            variants = report.variants.mapValues { (_, tasks) -> sharing.texts(tasks) },
            groovy = sharing.texts(report.groovy),
            classpath = sharing.jars(report.classpath),
            unable = report.unable,
            dependencies = report.dependencies,
        )
    }
}

@Serializable
private class LintReport @SkippedByGeneratedSerializer constructor() {
    val agp: String? = null
    val version: String? = null
    val checks: List<String> = emptyList()
    val config: String? = null
    val baseline: String? = null
    val variants: Map<String, List<String>> = emptyMap()
    val groovy: List<String> = emptyList()
    val classpath: List<String> = emptyList()
    val unable: String? = null
    val dependencies: Boolean = false
}
