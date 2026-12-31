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

package com.toasttab.entangler.workspace

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal class SyncEntry(
    val asked: String = "",
    val started: String = "",
    val queueSeconds: Double = 0.0,
    val checkout: String = "",
    val build: String = "",
    val trigger: String? = null,
    val triggerPath: String? = null,
    val outcome: String = "",
    val failure: String? = null,
    val seconds: Double = 0.0,
    val routed: Routed? = null,
) {
    fun line(): String =
        LINE.encodeToString(this)
}

@Serializable
internal class Routed(
    val route: String = "",
    val drawn: Boolean = false,
    val forced: String? = null,
    val block: Long? = null,
    val blockRoute: String? = null,
    val blockSeconds: Long? = null,
    val load: Double? = null,
    val gradleSeconds: Double? = null,
    val readAgain: Int? = null,
    val reused: Int? = null,
    val gradleSaid: String? = null,
    val daemon: Long? = null,
    val daemonStartedForRequest: Boolean? = null,
    val daemonAgeSeconds: Long? = null,
    val afresh: Boolean? = null,
    val named: Int? = null,
    val first: Boolean? = null,
    val ownDaemon: Boolean? = null,
    val agent: String? = null,
    val tooling: String? = null,
    val discardedProject: String? = null,
    val discardedFact: String? = null,
    val audited: Boolean = false,
    val audit: String? = null,
    val auditSeconds: Double? = null,
    val differs: Map<String, List<String>>? = null,
    val reordered: Map<String, List<String>>? = null,
)

private val LINE =
    Json {
        encodeDefaults = true
        explicitNulls = false
    }
