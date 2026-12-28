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

import com.diffplug.gradle.spotless.FormatExtension
import com.diffplug.gradle.spotless.SpotlessExtension
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure

/**
 * Configures Spotless to add license headers to files in the project directory that no other format covers. Files
 * matching [blockCommented] get a block comment. Files matching [hashCommented] get line comments after any `#!` line.
 */
fun Project.licenseHeaders(blockCommented: List<String>, hashCommented: List<String>) {
    pluginManager.apply("com.diffplug.spotless")

    configure<SpotlessExtension> {
        format("blockCommentedLicense") {
            target(blockCommented)
            targetExclude("**/build/**", "**/.gradle/**")
            blockCommentedLicenseHeader(this@licenseHeaders)
        }

        format("hashCommentedLicense") {
            target(hashCommented)
            hashCommentedLicenseHeader(this@licenseHeaders)
        }
    }
}

internal fun FormatExtension.blockCommentedLicenseHeader(project: Project) {
    licenseHeaderFile(project.rootDir.resolve("gradle/license-header-c-style"), BLOCK_COMMENTED_DELIMITER)
}

internal fun FormatExtension.hashCommentedLicenseHeader(project: Project) {
    licenseHeaderFile(project.rootDir.resolve("gradle/license-header-hash-style"), HASH_COMMENTED_DELIMITER).skipLinesMatching("^#!")
}

private const val BLOCK_COMMENTED_DELIMITER = """(?!/\*\n \* Copyright \(c\) )\S"""

private val HASH_COMMENTED_LINES =
    listOf(
        """Copyright \(c\) """,
        "Licensed under the Apache License",
        "you may not use this file",
        "You may obtain a copy",
        """http://www\.apache\.org/licenses/""",
        "Unless required by applicable law",
        "distributed under the License",
        "WITHOUT WARRANTIES",
        "See the License for",
        "limitations under the License"
    )
private val HASH_COMMENTED_DELIMITER = HASH_COMMENTED_LINES.joinToString("|", "(?!#\\n|# (", "))\\S")
