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

@file:Suppress("UnusedPrivateProperty")

package com.toasttab.entangler.analyzer.spotless.sync

import org.gradle.api.DefaultTask
import java.io.File
import java.io.Serializable
import java.nio.charset.Charset

internal class SpotlessExtension(
    private val formats: Map<String, FormatExtension>
) {
    val lineEndings = "UNIX"
    val encoding: Charset = Charsets.UTF_8
}

internal class FormatExtension(
    private val target: Any?,
    private val targetExclude: Any?,
    private val lineEndings: String?,
    private val encoding: Charset?,
    val ratchetFrom: String? = null,
    private val lintSuppressions: List<LintSuppression> = emptyList()
)

internal class LintSuppression(
    val path: String,
    val step: String,
    val shortCode: String
)

internal abstract class SpotlessTask : DefaultTask() {
    var stepsInternalRoundtrip = Roundtrip(emptyList())
}

internal class Roundtrip(
    val steps: List<Any>
)

class Step(
    val name: String,
    private val files: List<File>,
    private val paths: List<String>
) : Serializable
