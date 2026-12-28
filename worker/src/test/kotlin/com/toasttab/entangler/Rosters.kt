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
import com.toasttab.entangler.analyzer.api.Tooling
import com.toasttab.entangler.analyzer.buf.BufSections
import com.toasttab.entangler.analyzer.buf.BufStandIn
import com.toasttab.entangler.analyzer.buf.BufTooling
import com.toasttab.entangler.analyzer.detekt.DetektSections
import com.toasttab.entangler.analyzer.detekt.DetektStandIn
import com.toasttab.entangler.analyzer.detekt.DetektTooling
import com.toasttab.entangler.analyzer.lint.LintSections
import com.toasttab.entangler.analyzer.lint.LintStandIn
import com.toasttab.entangler.analyzer.lint.LintTooling
import com.toasttab.entangler.analyzer.spotless.SpotlessSections
import com.toasttab.entangler.analyzer.spotless.SpotlessStandIn
import com.toasttab.entangler.analyzer.spotless.SpotlessTooling

private class Named(
    override val id: String,
    override val cost: Int,
    override val standIn: StandIn,
    override val tooling: Tooling,
    override val rank: Int = cost,
    override val establishes: Set<Ground> = emptySet(),
    override val restsOn: Set<Ground> = setOf(Ground.SOURCE),
) : Analyzer {
    override fun plan(target: Target): Plan =
        Plan.NotApplicable
}

internal val builtIn =
    Roster(listOf(BufSections, DetektSections, LintSections, SpotlessSections)) {
        listOf(
            Named("spotless", 10, SpotlessStandIn, SpotlessTooling, establishes = setOf(Ground.SOURCE), restsOn = emptySet()),
            Named("buf", 20, BufStandIn, BufTooling, rank = 60),
            Named("detekt", 30, DetektStandIn(false), DetektTooling),
            Named("detekt-tr", 40, DetektStandIn(true), DetektTooling, establishes = setOf(Ground.COMPILES)),
            Named("lint", 50, LintStandIn, LintTooling, restsOn = setOf(Ground.SOURCE, Ground.COMPILES)),
        )
    }
