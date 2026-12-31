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

package com.example.todo.checks

import com.android.tools.lint.client.api.IssueRegistry
import com.android.tools.lint.client.api.Vendor
import com.android.tools.lint.detector.api.CURRENT_API
import com.android.tools.lint.detector.api.Issue

/** The to-do app's own lint checks. */
class TodoIssues : IssueRegistry() {
    override val issues: List<Issue> = listOf(ShoutDetector.SHOUT, IndexDetector.LOOSE, IndexDetector.CROWDED)
    override val api: Int = CURRENT_API
    override val vendor: Vendor = Vendor(vendorName = "The to-do app", identifier = "todo")
}
