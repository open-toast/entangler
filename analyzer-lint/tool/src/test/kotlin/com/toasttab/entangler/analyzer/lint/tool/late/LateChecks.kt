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

package com.toasttab.entangler.analyzer.lint.tool.late

import com.android.ide.common.rendering.api.ResourceNamespace
import com.android.resources.ResourceType
import com.android.tools.lint.client.api.IssueRegistry
import com.android.tools.lint.client.api.ResourceRepositoryScope
import com.android.tools.lint.client.api.UElementHandler
import com.android.tools.lint.client.api.Vendor
import com.android.tools.lint.detector.api.CURRENT_API
import com.android.tools.lint.detector.api.Category
import com.android.tools.lint.detector.api.Context
import com.android.tools.lint.detector.api.Detector
import com.android.tools.lint.detector.api.Implementation
import com.android.tools.lint.detector.api.Incident
import com.android.tools.lint.detector.api.Issue
import com.android.tools.lint.detector.api.JavaContext
import com.android.tools.lint.detector.api.LintMap
import com.android.tools.lint.detector.api.Scope
import com.android.tools.lint.detector.api.Severity
import com.android.tools.lint.detector.api.SourceCodeScanner
import org.jetbrains.uast.UElement
import org.jetbrains.uast.ULiteralExpression

private const val LAYOUT = "@layout/"
private const val STRING = "@string/"
private const val KEY_LAYOUT = "layout"

private fun Context.has(scope: ResourceRepositoryScope, whole: Boolean, type: ResourceType, name: String): Boolean =
    client.getResources(if (whole) mainProject else project, scope).getResources(ResourceNamespace.TODO(), type, name).isNotEmpty()

class NamesLayout :
    Detector(),
    SourceCodeScanner {
    override fun getApplicableUastTypes(): List<Class<out UElement>> =
        listOf(ULiteralExpression::class.java)

    override fun createUastHandler(context: JavaContext): UElementHandler =
        object : UElementHandler() {
            override fun visitLiteralExpression(node: ULiteralExpression) {
                val layout = (node.value as? String)?.takeIf { it.startsWith(LAYOUT) }?.removePrefix(LAYOUT) ?: return
                val incident = Incident(LateChecks.NAMES_LAYOUT, node, context.getLocation(node), "names the layout $layout")
                val whole = context.isGlobalAnalysis()
                val scope = if (whole) ResourceRepositoryScope.LOCAL_DEPENDENCIES else ResourceRepositoryScope.PROJECT_ONLY
                when {
                    context.has(scope, whole, ResourceType.LAYOUT, layout) -> context.report(incident)
                    !whole -> context.report(incident, map().put(KEY_LAYOUT, layout))
                }
            }
        }

    override fun filterIncident(context: Context, incident: Incident, map: LintMap): Boolean {
        val layout = map.getString(KEY_LAYOUT) ?: return false
        return context.has(ResourceRepositoryScope.LOCAL_DEPENDENCIES, true, ResourceType.LAYOUT, layout)
    }
}

class NamesString :
    Detector(),
    SourceCodeScanner {
    override fun getApplicableUastTypes(): List<Class<out UElement>> =
        listOf(ULiteralExpression::class.java)

    override fun createUastHandler(context: JavaContext): UElementHandler =
        object : UElementHandler() {
            override fun visitLiteralExpression(node: ULiteralExpression) {
                val name = (node.value as? String)?.takeIf { it.startsWith(STRING) }?.removePrefix(STRING) ?: return
                if (context.has(ResourceRepositoryScope.LOCAL_DEPENDENCIES, context.isGlobalAnalysis(), ResourceType.STRING, name)) {
                    context.report(LateChecks.NAMES_STRING, node, context.getLocation(node), "names the string $name")
                }
            }
        }
}

class LateChecks : IssueRegistry() {
    override val api = CURRENT_API
    override val vendor = Vendor("entangler")
    override val issues = listOf(NAMES_LAYOUT, NAMES_STRING)

    companion object {
        val NAMES_LAYOUT = planted("NamesLayout", NamesLayout::class.java)
        val NAMES_STRING = planted("NamesString", NamesString::class.java)

        private fun planted(id: String, detector: Class<out Detector>): Issue =
            Issue.create(
                id,
                id,
                "Planted to tell which of the module's resources a check is given, and when.",
                Category.CORRECTNESS,
                5,
                Severity.ERROR,
                Implementation(detector, Scope.JAVA_FILE_SCOPE),
            )
    }
}
