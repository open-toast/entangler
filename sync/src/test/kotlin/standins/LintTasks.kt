package com.android.build.gradle.internal.lint

import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty

abstract class AndroidLintTask : DefaultTask()

abstract class AndroidLintTextOutputTask : DefaultTask()

abstract class AndroidLintGlobalTask : DefaultTask()

abstract class AndroidLintCopyReportTask : DefaultTask()

abstract class AndroidLintAnalysisTask : DefaultTask() {
    abstract val lintModelDirectory: DirectoryProperty
}

abstract class LintModelWriterTask : DefaultTask() {
    abstract val outputDirectory: DirectoryProperty
}
