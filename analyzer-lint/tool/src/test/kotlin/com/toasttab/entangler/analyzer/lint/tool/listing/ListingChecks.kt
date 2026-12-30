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

package com.toasttab.entangler.analyzer.lint.tool.listing

import com.android.tools.lint.client.api.IssueRegistry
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
import com.android.tools.lint.detector.api.Location
import com.android.tools.lint.detector.api.Project
import com.android.tools.lint.detector.api.Scope
import com.android.tools.lint.detector.api.Severity
import com.android.tools.lint.detector.api.SourceCodeScanner
import org.jetbrains.uast.UElement
import org.jetbrains.uast.ULiteralExpression
import java.io.File
import java.util.EnumSet

private const val PLAIN = "plain"
private const val SETTLED = "settled"
private const val COUNTED = "counted"
private const val WHOLE = "whole"

class SettlesLate :
    Detector(),
    SourceCodeScanner {
    override fun getApplicableUastTypes(): List<Class<out UElement>> =
        listOf(ULiteralExpression::class.java)

    override fun createUastHandler(context: JavaContext): UElementHandler =
        object : UElementHandler() {
            override fun visitLiteralExpression(node: ULiteralExpression) {
                when (node.value) {
                    PLAIN -> context.report(PLAIN_STRING, node, context.getLocation(node), "names $PLAIN")
                    WHOLE -> context.report(PLAIN_STRING, node, Location.create(context.file), "names $WHOLE")
                    SETTLED -> context.report(Incident(SETTLED_STRING, node, context.getLocation(node), "names $SETTLED"), map())
                }
            }
        }

    override fun filterIncident(context: Context, incident: Incident, map: LintMap): Boolean {
        if (context.mainProject.isLibrary) {
            return false
        }
        return allowed(context.mainProject).isEmpty()
    }

    private fun allowed(project: Project): List<File> =
        (project.javaSourceFolders + project.generatedSourceFolders)
            .map { it.parentFile.resolve("allowed") }
            .filter { it.isDirectory }
            .flatMap { it.walkTopDown().filter(File::isFile).toList() }
}

class CountsFirst :
    Detector(),
    SourceCodeScanner {
    private var files = 0

    override fun beforeCheckEachProject(context: Context) {
        files = File(context.project.dir, "src").walkTopDown().count { it.isFile }
    }

    override fun getApplicableUastTypes(): List<Class<out UElement>> =
        listOf(ULiteralExpression::class.java)

    override fun createUastHandler(context: JavaContext): UElementHandler =
        object : UElementHandler() {
            override fun visitLiteralExpression(node: ULiteralExpression) {
                if (node.value == COUNTED) {
                    context.report(COUNTED_STRING, node, context.getLocation(node), "names $COUNTED among $files files")
                    context.report(COUNTED_QUIETLY, node, context.getLocation(node), "names $COUNTED among $files files")
                }
            }
        }
}

class SettlingChecks : IssueRegistry() {
    override val api = CURRENT_API
    override val vendor = Vendor("entangler")
    override val issues = listOf(PLAIN_STRING, SETTLED_STRING)
}

class ListingChecks : IssueRegistry() {
    override val api = CURRENT_API
    override val vendor = Vendor("entangler")
    override val issues = listOf(PLAIN_STRING, SETTLED_STRING, COUNTED_STRING, COUNTED_QUIETLY)
}

private val PLAIN_STRING = planted("PlainString", SettlesLate::class.java, Severity.ERROR)
private val SETTLED_STRING = planted("SettledString", SettlesLate::class.java, Severity.ERROR)
private val COUNTED_STRING = planted("CountedString", CountsFirst::class.java, Severity.ERROR)
private val COUNTED_QUIETLY = planted("CountedQuietly", CountsFirst::class.java, Severity.WARNING)

private fun planted(id: String, detector: Class<out Detector>, severity: Severity): Issue =
    Issue.create(
        id,
        id,
        "Planted to tell what lint makes of a check that lists the module's files.",
        Category.CORRECTNESS,
        5,
        severity,
        Implementation(
            detector,
            EnumSet.of(Scope.JAVA_FILE, Scope.TEST_SOURCES),
            EnumSet.of(Scope.JAVA_FILE),
            EnumSet.of(Scope.TEST_SOURCES),
        ),
    )
