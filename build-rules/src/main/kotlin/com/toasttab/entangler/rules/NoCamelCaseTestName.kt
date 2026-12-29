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

package com.toasttab.entangler.rules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import org.jetbrains.kotlin.psi.KtNamedFunction

/** A rule that flags JUnit-annotated tests unless the function name is a sentence in backticks with spaces between words. */
class NoCamelCaseTestName(
    config: Config
) : Rule(config, "A test's name is a sentence in backticks that says what is observed.") {
    override fun visitNamedFunction(function: KtNamedFunction) {
        super.visitNamedFunction(function)
        val name = function.nameIdentifier?.text ?: return
        val test = function.annotationEntries.any { it.shortName?.asString() in TESTS }
        if (test && !(name.startsWith('`') && ' ' in name)) {
            report(Finding(Entity.atName(function), "Name the test $name as a sentence in backticks."))
        }
    }
}

private val TESTS = setOf("Test", "ParameterizedTest", "RepeatedTest", "TestFactory", "TestTemplate")
