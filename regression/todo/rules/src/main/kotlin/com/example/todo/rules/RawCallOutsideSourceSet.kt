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

package com.example.todo.rules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import org.jetbrains.kotlin.analysis.api.analyze
import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
import org.jetbrains.kotlin.analysis.api.resolution.symbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolOrigin
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression

/**
 * Reports a call of a function whose name begins with `raw` from outside the source set that declares the function, which the
 * rule tells from where the compiler has the function from: a file the task reads as source, or compiled classes.
 */
class RawCallOutsideSourceSet(
    config: Config,
) : Rule(config, "A raw function is called only in the source set that declares it."),
    RequiresAnalysisApi {
    override fun visitCallExpression(expression: KtCallExpression) {
        val name = (expression.calleeExpression as? KtNameReferenceExpression)?.getReferencedName()
        if (name?.startsWith("raw") == true) {
            analyze(expression) {
                val origin = expression.resolveToCall()?.successfulFunctionCallOrNull()?.symbol?.origin
                if (origin != null && origin != KaSymbolOrigin.SOURCE) {
                    report(Finding(Entity.from(expression), "$name is declared outside this source set."))
                }
            }
        }
        super.visitCallExpression(expression)
    }
}
