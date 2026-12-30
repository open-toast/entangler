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

package com.toasttab.entangler.analyzer.lint.tool

import com.android.tools.lint.detector.api.Issue

/**
 * A record of checks that requested lint model data the runs for a single request couldn't supply as the build would.
 *
 * The build's lint task supplies the model's variant, which identifies compile dependencies by their coordinates. A check
 * can reach a different conclusion if it requests a missing variant or looks up a jar the model doesn't list.
 *
 * The nearest caller on the stack that belongs to a detector or lint's client determines who made the request. Nested
 * classes count as part of their detector. Requests from lint's client get lint's own answer. So do desugaring lookups,
 * since the project already has the build's desugaring lists.
 */
class ModelAsks {
    private val checks = mutableMapOf<String, Set<String>>()
    private val failing = mutableSetOf<String>()
    private val unanswered = mutableSetOf<String>()
    private val walker = StackWalker.getInstance()

    /** The sorted IDs of issues whose findings these runs cannot reliably report. */
    val untold: List<String>
        get() = unanswered.flatMap(checks::getValue).sorted()

    /** The IDs in [untold] that fail the build, in sorted order. */
    val unchecked: List<String>
        get() = untold.filter(failing::contains)

    /** Registers the detectors for the [issues] checked in this run and marks the [errors] that fail the build. */
    fun watch(issues: Collection<Issue>, errors: Collection<Issue>) {
        issues.groupBy({ it.implementation.detectorClass.name }, { it.id }).forEach { (detector, ids) -> checks[detector] = ids.toSet() }
        failing += errors.map { it.id }
    }

    /** Returns the requesting detector's class name, or null if lint's client made the request or no detector was found. */
    fun asker(): String? {
        val nearest =
            walker.walk { frames ->
                frames
                    .map { frame -> detector(frame.className) ?: CLIENT.takeIf { client(frame.className) } }
                    .filter { it != null }
                    .findFirst()
            }
        return nearest.orElse(null).takeIf { it != CLIENT }
    }

    /** Records that [detector] requested model data these runs couldn't supply as the build would. */
    fun unanswered(detector: String) {
        unanswered += detector
    }

    private fun detector(name: String): String? =
        generateSequence(name) { nested -> nested.substringBeforeLast('$', "").ifEmpty { null } }.firstOrNull(checks::containsKey)

    private fun client(name: String): Boolean =
        when {
            name.startsWith(CLIENT_API) -> !name.startsWith(EVALUATOR)
            name.startsWith(DESUGARED) -> true
            name.startsWith(COMMAND_LINE) -> '.' !in name.removePrefix(COMMAND_LINE) && OURS.none(name::startsWith)
            else -> false
        }
}

private const val CLIENT = ""
private const val CLIENT_API = "com.android.tools.lint.client.api."
private const val EVALUATOR = "com.android.tools.lint.client.api.JavaEvaluator"
private const val DESUGARED = "com.android.tools.lint.checks.DesugaredMethodLookup"
private const val COMMAND_LINE = "com.android.tools.lint."
private val OURS = listOf("com.android.tools.lint.ManualProject", "com.android.tools.lint.AnsweredVariant", "com.android.tools.lint.PooledMain")
