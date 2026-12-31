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

package com.toasttab.entangler.analyzer.spotless.settings

/**
 * Settings for applying one Spotless format to a file. The request uses the file's real path.
 *
 * @property ending the line ending to use in the formatted file
 * @property steps the formatting steps in execution order
 * @property configs additional settings files the steps may read for this file, mapped to identifiers for their
 *     current contents
 */
class SpotlessSettings(
    val ending: String,
    val steps: List<Step>,
    val configs: Map<String, String>,
) {
    /**
     * A configured Spotless step.
     *
     * @property name the step's name in the build
     * @property id an ID shared by steps with identical configurations
     * @property bytes the step serialized by the sync
     * @property local a map from each checkout-relative path the step references to the file to read in its place
     * @property file a file containing the supplied content for steps that read from disk, or null for steps that use the
     *     content directly
     * @property unreported codes the build suppresses for this step in this file, or `*` to suppress all codes
     */
    class Step(
        val name: String,
        val id: String,
        val bytes: ByteArray,
        val local: Map<String, String>,
        val file: String?,
        val unreported: List<String>,
    )
}

/** The severity of an issue a step reports but can't fix. Its location refers to the rewritten file. */
const val UNCORRECTED = "uncorrected"

/** The severity of a finding that names the step that couldn't process the content and explains why it failed. */
const val FAILED = "failed"

/** The wildcard Spotless 8.12.0 uses to match any file, step or lint code in a suppression. */
const val ANY = "*"
