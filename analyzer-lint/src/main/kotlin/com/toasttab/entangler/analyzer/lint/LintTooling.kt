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
import com.toasttab.entangler.analyzer.api.ResolvedTool
import com.toasttab.entangler.analyzer.api.Tooling
import com.toasttab.entangler.analyzer.api.Versioned
import com.toasttab.entangler.analyzer.lint.LintWiring

internal object LintTooling : Tooling {
    override fun tools(project: ProjectWiring): List<ResolvedTool> =
        listOfNotNull(project.lint?.let { ResolvedTool(LINT, it.runs, it.classpath, it.unable) })

    override fun artifacts(reported: Reported): List<String> =
        reported.projects.flatMap { it.lint?.checks.orEmpty() }

    override fun versions(reported: Reported): List<Versioned> =
        reported.projects.mapNotNull { it.lint?.agp }.map { Versioned(FOLLOWED, ANDROID_PLUGIN, it) }
}

internal fun lintVersion(agp: String): String? =
    agp.substringBefore('.').toIntOrNull()?.let { "${it + AGP_TO_LINT_MAJOR}.${agp.substringAfter('.')}" }

internal val LintWiring.runs: String?
    get() = version ?: agp?.let(::lintVersion)

private const val FOLLOWED = "android-lint"
private val ANDROID_PLUGIN = listOf("com.android.tools.build", "com.android.application", "com.android.library")
private const val AGP_TO_LINT_MAJOR = 23
