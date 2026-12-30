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

package com.toasttab.entangler.analyzer.lint.tool.modeled

import com.android.tools.lint.client.api.IssueRegistry
import com.android.tools.lint.client.api.UElementHandler
import com.android.tools.lint.client.api.Vendor
import com.android.tools.lint.detector.api.CURRENT_API
import com.android.tools.lint.detector.api.Category
import com.android.tools.lint.detector.api.Detector
import com.android.tools.lint.detector.api.Implementation
import com.android.tools.lint.detector.api.Issue
import com.android.tools.lint.detector.api.JavaContext
import com.android.tools.lint.detector.api.Scope
import com.android.tools.lint.detector.api.Severity
import com.android.tools.lint.detector.api.SourceCodeScanner
import org.jetbrains.uast.UClass
import org.jetbrains.uast.UElement

class AsksVariant :
    Detector(),
    SourceCodeScanner {
    override fun getApplicableUastTypes(): List<Class<out UElement>> =
        listOf(UClass::class.java)

    override fun createUastHandler(context: JavaContext): UElementHandler =
        object : UElementHandler() {
            override fun visitClass(node: UClass) {
                val variant = context.project.buildVariant ?: return
                context.report(MODEL_PACKAGE, node, context.getNameLocation(node), "built as ${variant.`package`}")
            }
        }
}

class AsksCoordinates :
    Detector(),
    SourceCodeScanner {
    override fun getApplicableUastTypes(): List<Class<out UElement>> =
        listOf(UClass::class.java)

    override fun createUastHandler(context: JavaContext): UElementHandler =
        object : UElementHandler() {
            override fun visitClass(node: UClass) {
                val coordinates = context.project.mavenCoordinate ?: return
                context.report(MODEL_GROUP, node, context.getNameLocation(node), "published in ${coordinates.groupId}")
            }
        }
}

class ModelChecks : IssueRegistry() {
    override val api = CURRENT_API
    override val vendor = Vendor("entangler")
    override val issues = listOf(MODEL_PACKAGE, MODEL_GROUP)
}

private val MODEL_PACKAGE = planted("ModelPackage", Severity.ERROR, AsksVariant::class.java)
private val MODEL_GROUP = planted("ModelGroup", Severity.WARNING, AsksCoordinates::class.java)

private fun planted(id: String, severity: Severity, detector: Class<out Detector>): Issue =
    Issue.create(
        id,
        id,
        "Planted to tell what lint's project says of the build's lint model.",
        Category.CORRECTNESS,
        5,
        severity,
        Implementation(detector, Scope.JAVA_FILE_SCOPE),
    )
