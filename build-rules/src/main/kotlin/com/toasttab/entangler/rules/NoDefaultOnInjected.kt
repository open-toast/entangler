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
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtFunctionType
import org.jetbrains.kotlin.psi.KtNullableType
import org.jetbrains.kotlin.psi.KtTypeElement

/**
 * A rule that flags default values on function-typed constructor parameters. Callers must supply the probe, clock or
 * reader. The rule ignores parameters of other types.
 */
class NoDefaultOnInjected(
    config: Config
) : Rule(config, "A function a class is constructed with has no default, so that each caller says which one it gets.") {
    override fun visitClass(klass: KtClass) {
        super.visitClass(klass)
        val constructors = listOfNotNull(klass.primaryConstructor) + klass.secondaryConstructors
        constructors
            .flatMap { it.valueParameters }
            .filter { it.hasDefaultValue() && it.typeReference?.typeElement.isFunction() }
            .forEach { report(Finding(Entity.atName(it), "${it.name} of ${klass.name} is a function with a default value.")) }
    }

    private fun KtTypeElement?.isFunction(): Boolean =
        when (this) {
            is KtFunctionType -> true
            is KtNullableType -> innerType.isFunction()
            else -> false
        }
}
