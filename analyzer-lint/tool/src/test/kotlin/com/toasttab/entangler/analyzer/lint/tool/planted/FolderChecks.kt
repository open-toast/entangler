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

class InUnitTestFolder :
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
            if (file.parentFile in context.project.unitTestSourceFolders) {
                context.report(FolderChecks.IN_UNIT_TEST_FOLDER, node, context.getNameLocation(node), "in a unit-test folder")
            }
        }
    }
}

class FolderChecks : IssueRegistry() {
    override val api = CURRENT_API
    override val vendor = Vendor("entangler")
    override val issues = listOf(IN_UNIT_TEST_FOLDER)

    companion object {
        val IN_UNIT_TEST_FOLDER =
            Issue.create(
                "InUnitTestFolder",
                "In a unit-test folder",
                "Planted to tell whether the project names its unit-test source folders.",
                Category.CORRECTNESS,
                5,
                Severity.ERROR,
                Implementation(InUnitTestFolder::class.java, Scope.JAVA_FILE_SCOPE),
            )
    }
}
