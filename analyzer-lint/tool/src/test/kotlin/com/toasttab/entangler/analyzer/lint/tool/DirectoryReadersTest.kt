package com.toasttab.entangler.analyzer.lint.tool

import com.android.tools.lint.client.api.UElementHandler
import com.android.tools.lint.detector.api.Category
import com.android.tools.lint.detector.api.Context
import com.android.tools.lint.detector.api.Detector
import com.android.tools.lint.detector.api.Implementation
import com.android.tools.lint.detector.api.Issue
import com.android.tools.lint.detector.api.JavaContext
import com.android.tools.lint.detector.api.Scope
import com.android.tools.lint.detector.api.Severity
import com.android.tools.lint.detector.api.SourceCodeScanner
import com.google.common.truth.Truth.assertThat
import org.jetbrains.uast.UClass
import org.junit.jupiter.api.Test
import java.io.File

private class WalksSources :
    Detector(),
    SourceCodeScanner {
    var fakes = emptyList<String>()

    override fun beforeCheckEachProject(context: Context) {
        fakes = File(context.project.dir, "src/testFixtures").walkTopDown().map { it.name }.toList()
    }
}

private class ListsInHandler :
    Detector(),
    SourceCodeScanner {
    override fun createUastHandler(context: JavaContext): UElementHandler =
        Handler(context)

    private class Handler(
        private val context: JavaContext
    ) : UElementHandler() {
        override fun visitClass(node: UClass) {
            context.project.javaSourceFolders.forEach { it.listFiles() }
        }
    }
}

private class NamesDirectory :
    Detector(),
    SourceCodeScanner {
    var legacy = false

    override fun beforeCheckEachProject(context: Context) {
        legacy = context.project.dir.name == "legacy"
    }
}

private class ListsElsewhere :
    Detector(),
    SourceCodeScanner {
    var entries = 0

    override fun beforeCheckEachProject(context: Context) {
        entries = File(System.getProperty("java.io.tmpdir")).listFiles().orEmpty().size
    }
}

private fun issue(id: String, detector: Class<out Detector>): Issue =
    Issue.create(id, id, id, Category.CORRECTNESS, 5, Severity.ERROR, Implementation(detector, Scope.JAVA_FILE_SCOPE))

class DirectoryReadersTest {
    @Test
    fun `detects module directory listings by the detector or a nested class`() {
        val issues =
            listOf(
                issue("Walks", WalksSources::class.java),
                issue("WalksToo", WalksSources::class.java),
                issue("Nested", ListsInHandler::class.java),
                issue("Names", NamesDirectory::class.java),
                issue("Elsewhere", ListsElsewhere::class.java),
            )

        assertThat(DirectoryReaders.among(issues).map { it.id }).containsExactly("Walks", "WalksToo", "Nested").inOrder()
    }
}
