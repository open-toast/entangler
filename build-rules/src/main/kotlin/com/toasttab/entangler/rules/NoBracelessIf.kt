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
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtIfExpression

/**
 * A rule that flags an `if` without an `else` when its body lacks braces. For an `if` with an `else`, detekt's
 * `BracesOnIfStatements` allows single-line expressions without braces and requires braces for multiline expressions.
 */
class NoBracelessIf(
    config: Config
) : Rule(config, "An if without an else has its body in braces.") {
    override fun visitIfExpression(expression: KtIfExpression) {
        super.visitIfExpression(expression)
        val body = expression.then
        if (expression.`else` == null && body != null && body !is KtBlockExpression) {
            report(Finding(Entity.from(body), "Put the body of this if in braces, on lines of its own."))
        }
    }
}
