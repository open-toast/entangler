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
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtObjectDeclaration

/**
 * A rule that flags companion objects unless they contain a `@JvmStatic` declaration, which needs the companion object to
 * expose a static member on the enclosing class. It checks only the test sources selected by `includes`.
 */
class NoCompanionInTest(
    config: Config
) : Rule(config, "Tests keep fixtures and constants at the top level of the file, not in a companion object.") {
    override fun visitObjectDeclaration(declaration: KtObjectDeclaration) {
        super.visitObjectDeclaration(declaration)
        if (declaration.isCompanion() && declaration.declarations.none { it.isStatic() }) {
            report(Finding(Entity.from(declaration), "Move what this companion object holds to the top level of the file."))
        }
    }

    private fun KtDeclaration.isStatic(): Boolean =
        annotationEntries.any { it.shortName?.asString() == "JvmStatic" }
}
