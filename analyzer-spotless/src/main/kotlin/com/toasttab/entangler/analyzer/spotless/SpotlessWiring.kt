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

package com.toasttab.entangler.analyzer.spotless

import com.toasttab.entangler.analyzer.api.ProjectWiring
import com.toasttab.entangler.analyzer.api.Reported
import com.toasttab.entangler.analyzer.api.SectionParser
import com.toasttab.entangler.analyzer.api.Sharing
import com.toasttab.entangler.analyzer.api.Synced
import com.toasttab.entangler.analyzer.api.Tree
import com.toasttab.entangler.analyzer.api.TreeReport
import com.toasttab.entangler.analyzer.api.reported
import com.toasttab.entangler.analyzer.spotless.settings.ANY
import com.toasttab.entangler.serialization.SkippedByGeneratedSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.util.Base64

/** A Spotless formatting step with its [name] and the ID of its [state] in the build model. */
class SpotlessStep(
    val name: String,
    val state: String
)

/**
 * A Spotless format configured for a project.
 *
 * @property name the format's name in the build
 * @property ending Spotless's name for the line ending it writes
 * @property encoding the name of the character set Spotless uses to read and write files
 * @property targets files the format targets before exclusions
 * @property steps formatting steps in execution order
 * @property unable why the sync couldn't read the steps, or null if it read them
 * @property ratchet the build's name for the commit Spotless ratchets from, or null if it checks every file
 * @property suppressed findings the build tells Spotless to suppress
 */
class SpotlessFormat(
    val name: String,
    val ending: String,
    val encoding: String,
    val targets: List<Tree>,
    private val excluded: List<Tree>,
    val steps: List<SpotlessStep>,
    val unable: String?,
    val ratchet: String?,
    val suppressed: List<Suppression>,
) {
    /** Returns true if the format reads the file at [relPath]. */
    fun covers(relPath: String): Boolean =
        targets.any { it.covers(relPath) } && excluded.none { it.covers(relPath) }

    /** Returns the lint codes Spotless suppresses for [step] in the file at [relPath]. A `*` matches all codes. */
    fun unreported(relPath: String, step: String): List<String> =
        suppressed.filter { it.path in setOf(ANY, relPath) && it.step in setOf(ANY, step) }.map { it.code }
}

/**
 * A Spotless suppression for lint [code] from [step] in the file at checkout-relative [path]. A `*` in any field matches all
 * values for that field.
 */
@Serializable
class Suppression @SkippedByGeneratedSerializer constructor() {
    val path: String = ANY
    val step: String = ANY
    val code: String = ANY
}

/**
 * A project's Spotless configuration.
 *
 * @property lib Spotless jars the build loaded, as fetched by Gradle
 * @property formats the project's formats
 */
class SpotlessWiring(
    val lib: List<String>,
    val formats: List<SpotlessFormat>
) {
    /** Returns the formats that read the file at [relPath]. */
    fun formats(relPath: String): List<SpotlessFormat> =
        formats.filter { it.covers(relPath) }
}

/**
 * A Spotless step's configuration, serialized by the sync for use in any checkout of the repository.
 *
 * @property bytes the serialized step
 * @property local checkout-relative paths to files the step references inside the checkout
 * @property fetched files the step references outside the checkout that Gradle downloaded
 */
class StepState(
    val bytes: ByteArray,
    val local: List<String>,
    val fetched: List<String>
)

internal val ProjectWiring.spotless: SpotlessWiring?
    get() = section(SpotlessSections.id) as SpotlessWiring?

internal fun Synced.state(id: String): StepState? =
    shared(SpotlessSections.id, id) as StepState?

internal val Reported.states: List<StepState>
    get() = shared(SpotlessSections.id).filterIsInstance<StepState>()

internal object SpotlessSections : SectionParser {
    override val id: String = "spotless"

    override fun project(section: JsonObject, sharing: Sharing): SpotlessWiring {
        val report = section.reported<SpotlessReport>()
        return SpotlessWiring(
            lib = sharing.texts(report.lib),
            formats =
            report.formats.map { format ->
                SpotlessFormat(
                    name = sharing.text(format.name),
                    ending = sharing.text(format.ending),
                    encoding = sharing.text(format.encoding),
                    targets = sharing.trees(format.targets),
                    excluded = sharing.trees(format.excluded),
                    steps = format.steps.map { SpotlessStep(sharing.text(it.name), sharing.text(it.state.orEmpty())) },
                    unable = format.unable,
                    ratchet = format.ratchet,
                    suppressed = format.suppressed,
                )
            },
        )
    }

    override fun names(section: JsonObject): List<String> =
        section.reported<SpotlessReport>().formats.flatMap { it.steps }.mapNotNull { it.state }

    override fun shared(entry: JsonObject): StepState {
        val report = entry.reported<StepStateReport>()
        return StepState(Base64.getDecoder().decode(report.bytes), report.local, report.fetched)
    }
}

@Serializable
private class SpotlessReport @SkippedByGeneratedSerializer constructor() {
    val lib: List<String> = emptyList()
    val formats: List<FormatReport> = emptyList()
}

@Serializable
private class FormatReport @SkippedByGeneratedSerializer constructor() {
    val name: String = ""
    val ending: String = ""
    val encoding: String = ""
    val targets: List<TreeReport> = emptyList()
    val excluded: List<TreeReport> = emptyList()
    val steps: List<StepReport> = emptyList()
    val unable: String? = null
    val ratchet: String? = null
    val suppressed: List<Suppression> = emptyList()
}

@Serializable
private class StepReport @SkippedByGeneratedSerializer constructor() {
    val name: String = ""
    val state: String? = null
}

@Serializable
private class StepStateReport @SkippedByGeneratedSerializer constructor() {
    val bytes: String = ""
    val local: List<String> = emptyList()
    val fetched: List<String> = emptyList()
}
