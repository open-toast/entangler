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

import com.toasttab.entangler.analyzer.api.Patterns
import com.toasttab.entangler.analyzer.api.Reported
import com.toasttab.entangler.analyzer.api.StandIn
import com.toasttab.entangler.analyzer.api.Tooling
import com.toasttab.entangler.analyzer.api.Tree
import com.toasttab.entangler.analyzer.api.Unread
import com.toasttab.entangler.analyzer.api.Versioned
import com.toasttab.entangler.analyzer.api.builtFrom
import com.toasttab.entangler.analyzer.api.fetched

internal object SpotlessStandIn : StandIn {
    override fun unread(reported: Reported): Unread {
        val unread = mutableMapOf<Pair<String, Patterns>, Tree>()
        val read = mutableMapOf<Pair<String, Patterns>, Tree>()
        for (format in reported.projects.flatMap { it.spotless?.formats.orEmpty() }) {
            format.targets.forEach { (if (format.unable != null) unread else read).putIfAbsent(it.path to it.patterns, it) }
        }
        val local = reported.states.flatMap { it.local }.map { builtFrom(it) ?: it }
        return Unread(Unread.files(local) + unread.values, read.values.toList())
    }
}

internal object SpotlessTooling : Tooling {
    override fun artifacts(reported: Reported): List<String> =
        reported.states.flatMap { it.local }

    override fun versions(reported: Reported): List<Versioned> =
        (reported.projects.flatMap { it.spotless?.lib.orEmpty() } + reported.states.flatMap { it.fetched }).mapNotNull { fetched(SPOTLESS, it) }
}
