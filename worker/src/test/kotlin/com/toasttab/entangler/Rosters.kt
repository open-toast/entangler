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
import com.toasttab.entangler.analyzer.api.Ground
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.StandIn
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.lint.LintStandIn

private class Named(
    override val id: String,
    override val establishes: Set<Ground> = emptySet(),
    override val restsOn: Set<Ground> = setOf(Ground.SOURCE),
    override val standIn: StandIn = StandIn.Whole,
) : Analyzer {
    override fun plan(target: Target): Plan =
        Plan.NotApplicable
}

internal val builtIn =
    Roster {
        listOf(
            Named("spotless", establishes = setOf(Ground.SOURCE), restsOn = emptySet()),
            Named("detekt"),
            Named("detekt-tr", establishes = setOf(Ground.COMPILES)),
            Named("lint", restsOn = setOf(Ground.SOURCE, Ground.COMPILES), standIn = LintStandIn),
            Named("buf"),
        )
    }
