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

package com.toasttab.entangler.analyzer.lint.tool.planted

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
import com.intellij.openapi.vfs.VfsUtilCore
import org.jetbrains.uast.UClass
import org.jetbrains.uast.UElement

class InTestFolder :
    Detector(),
    SourceCodeScanner {
    override fun getApplicableUastTypes(): List<Class<out UElement>> =
        listOf(UClass::class.java)

    override fun createUastHandler(context: JavaContext): UElementHandler =
        Handler(context)

    private class Handler(
        private val context: JavaContext
    ) : UElementHandler() {
        override fun visitClass(node: UClass) {
            val file = node.sourcePsi?.containingFile?.virtualFile?.let(VfsUtilCore::virtualToIoFile) ?: return
            val project = context.project
            val folders =
                listOf(
                    IN_UNIT_TEST_FOLDER to project.unitTestSourceFolders,
                    IN_INSTRUMENTED_TEST_FOLDER to project.instrumentationTestSourceFolders,
                    IN_TEST_FIXTURES_FOLDER to project.testFixturesSourceFolders,
                )
            folders.filter { (_, named) -> file.parentFile in named }.forEach { (issue, _) ->
                context.report(issue, node, context.getNameLocation(node), "in a folder the project names")
            }
        }
    }
}

class FolderChecks : IssueRegistry() {
    override val api = CURRENT_API
    override val vendor = Vendor("entangler")
    override val issues = listOf(IN_UNIT_TEST_FOLDER, IN_INSTRUMENTED_TEST_FOLDER, IN_TEST_FIXTURES_FOLDER)
}

private val IN_UNIT_TEST_FOLDER = planted("InUnitTestFolder")
private val IN_INSTRUMENTED_TEST_FOLDER = planted("InInstrumentedTestFolder")
private val IN_TEST_FIXTURES_FOLDER = planted("InTestFixturesFolder")

private fun planted(id: String): Issue =
    Issue.create(
        id,
        id,
        "Planted to tell whether the project names its test and test-fixture source folders.",
        Category.CORRECTNESS,
        5,
        Severity.ERROR,
        Implementation(InTestFolder::class.java, Scope.JAVA_FILE_SCOPE),
    )
