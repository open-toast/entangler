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

import com.android.tools.lint.client.api.UElementHandler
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

/**
 * Reports a class named for a draft, and an index in a module that holds more than one. Only an index has it count the
 * module's files.
 */
class IndexDetector :
    Detector(),
    SourceCodeScanner {
    override fun getApplicableUastTypes(): List<Class<out UElement>> =
        listOf(UClass::class.java)

    override fun createUastHandler(context: JavaContext): UElementHandler =
        object : UElementHandler() {
            override fun visitClass(node: UClass) {
                val name = node.name.orEmpty()
                if (name.startsWith("Draft")) {
                    context.report(LOOSE, node, context.getNameLocation(node), "A draft is not kept in the sources")
                }
                if (name.endsWith("Index") && indexes(context) > 1) {
                    context.report(CROWDED, node, context.getNameLocation(node), "A module has one index")
                }
            }
        }

    private fun indexes(context: JavaContext): Int =
        context.project.javaSourceFolders.sumOf { folder ->
            folder.walkTopDown().count { it.name.endsWith("Index.kt") }
        }

    companion object {
        private val IMPLEMENTATION = Implementation(IndexDetector::class.java, Scope.JAVA_FILE_SCOPE)

        /** A class whose name begins with Draft. */
        val LOOSE: Issue =
            Issue.create(
                id = "TodoLoose",
                briefDescription = "A draft among the sources",
                explanation = "A class named for a draft is finished or removed.",
                category = Category.CORRECTNESS,
                severity = Severity.ERROR,
                implementation = IMPLEMENTATION
            )

        /** A second index in one module. */
        val CROWDED: Issue =
            Issue.create(
                id = "TodoCrowded",
                briefDescription = "More than one index",
                explanation = "A module keeps one index of its notes.",
                category = Category.CORRECTNESS,
                severity = Severity.ERROR,
                implementation = IMPLEMENTATION
            )
    }
}
