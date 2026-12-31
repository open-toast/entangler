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

package com.toasttab.entangler.analyzer.lint.tool.counted

import com.android.tools.lint.client.api.IssueRegistry
import com.android.tools.lint.client.api.Vendor
import com.android.tools.lint.detector.api.CURRENT_API
import com.android.tools.lint.detector.api.Category
import com.android.tools.lint.detector.api.Detector
import com.android.tools.lint.detector.api.Implementation
import com.android.tools.lint.detector.api.Issue
import com.android.tools.lint.detector.api.Scope
import com.android.tools.lint.detector.api.Severity
import com.android.tools.lint.detector.api.SourceCodeScanner

class Idle :
    Detector(),
    SourceCodeScanner

class CountedChecks : IssueRegistry() {
    init {
        System.setProperty(LOADS, (Integer.getInteger(LOADS, 0) + 1).toString())
    }

    override val api = CURRENT_API
    override val vendor = Vendor("entangler")
    override val issues = listOf(COUNTED)
}

const val LOADS = "entangler.counted.loads"

private val COUNTED =
    Issue.create(
        "Counted",
        "Counted",
        "Planted to tell how many times lint loads the jar of its checks.",
        Category.CORRECTNESS,
        5,
        Severity.ERROR,
        Implementation(Idle::class.java, Scope.JAVA_FILE_SCOPE),
    )
