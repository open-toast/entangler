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

package com.toasttab.entangler

import com.toasttab.entangler.analyzer.api.Analyzer
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.api.Verdict
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

internal class Keeping : Analyzer {
    private val open = ConcurrentHashMap.newKeySet<String>()
    val closed = ConcurrentLinkedQueue<String>()
    override val id = "keeping"

    override fun plan(target: Target): Plan {
        val module = target.relPath.substringBefore('/')
        return Plan.Run("fingerprint", Plan.Session("keeping:$module", module, listOf(module))) {
            open += module
            Verdict(Outcome.OK, emptyList())
        }
    }

    override fun release(environments: Collection<String>): Int {
        val closing = environments.filter(open::remove)
        closed += closing
        return closing.size
    }

    override fun kept(): String =
        "${open.size} sessions"
}
