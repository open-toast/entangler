package com.android.build.gradle.internal.lint

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.Nested

abstract class AndroidLintTask : DefaultTask() {
    @get:Nested
    abstract val lintTool: LintTool
}

abstract class AndroidLintTextOutputTask : DefaultTask()

abstract class AndroidLintGlobalTask : DefaultTask()

abstract class AndroidLintCopyReportTask : DefaultTask()

abstract class AndroidLintAnalysisTask : DefaultTask() {
    @get:Nested
    abstract val lintTool: LintTool
    abstract val lintModelDirectory: DirectoryProperty
}

abstract class LintTool {
    abstract val classpath: ConfigurableFileCollection
}

abstract class LintModelWriterTask : DefaultTask() {
    abstract val outputDirectory: DirectoryProperty
}
