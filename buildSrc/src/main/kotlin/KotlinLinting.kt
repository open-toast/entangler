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

import com.diffplug.gradle.spotless.SpotlessExtension
import com.diffplug.spotless.LineEnding
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure

/**
 * Configures Spotless to format Kotlin sources and scripts under `src` and scripts alongside `src`. This applies to the
 * project directory and each subdirectory named by [also]. Uses only ktlint's own rules, with a 145-character line limit. Each
 * file starts with the license header.
 */
fun Project.lintKotlin(vararg also: String) {
    pluginManager.apply("com.diffplug.spotless")

    val ktlintVersion = catalog.version("ktlint")
    val directories = listOf("") + also.map { "$it/" }

    configure<SpotlessExtension> {
        lineEndings = LineEnding.UNIX

        kotlin {
            ktlint(ktlintVersion).editorConfigOverride(EDITOR_CONFIG_OVERRIDE)
            blockCommentedLicenseHeader(this@lintKotlin)

            target(directories.map { "${it}src/**/*.kt" })
        }

        kotlinGradle {
            ktlint(ktlintVersion).editorConfigOverride(EDITOR_CONFIG_OVERRIDE)
            blockCommentedLicenseHeader(this@lintKotlin)

            target(directories.flatMap { listOf("${it}src/**/*.kts", "$it*.kts") })
        }
    }
}

private val EDITOR_CONFIG_OVERRIDE =
    mapOf(
        "max_line_length" to 145,
        "ktlint_ignore_back_ticked_identifier" to "true",
        "ktlint_class_signature_rule_force_multiline_when_parameter_count_greater_or_equal_than" to 1,
        "ktlint_function_signature_body_expression_wrapping" to "always",
        "ktlint_standard_trailing-comma-on-call-site" to "disabled",
        "ktlint_standard_trailing-comma-on-declaration-site" to "disabled",
        "ktlint_standard_discouraged-comment-location" to "disabled",
        "ij_kotlin_packages_to_use_import_on_demand" to "",
        "ktlint_standard_no-unused-imports" to "enabled",
        "ktlint_standard_multiline-expression-wrapping" to "enabled",
        "ktlint_standard_argument-list-wrapping" to "enabled",
        "ktlint_standard_binary-expression-wrapping" to "enabled",
        "ktlint_standard_condition-wrapping" to "enabled",
        "ktlint_standard_function-literal" to "enabled"
    )
