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

package com.toasttab.entangler.regression.extension

import com.toasttab.entangler.analyzer.api.Analyzer
import com.toasttab.entangler.analyzer.api.AnalyzerProvider
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.Host
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.api.Verdict

/** The analyzer provider installed by the `extension` regression command. Its analyzer reports one finding per `.sample` file. */
class SampleProvider : AnalyzerProvider {
    override fun analyzers(host: Host): List<Analyzer> =
        listOf(Sample)
}

internal object Sample : Analyzer {
    override val id: String = "sample"

    override fun plan(target: Target): Plan =
        if (target.relPath.endsWith(".sample")) {
            Plan.Run("sample", null) { Verdict(Outcome.OK, listOf(Finding(id, "SampleRule", "a sample finding", 1, 1))) }
        } else {
            Plan.NotApplicable
        }
}
