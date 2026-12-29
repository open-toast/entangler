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
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtPackageDirective
import org.jetbrains.kotlin.psi.KtSimpleNameExpression
import org.jetbrains.kotlin.psi.KtUserType
import org.jetbrains.kotlin.psi.psiUtil.getParentOfType

/**
 * A rule that flags each use of an imported or fully qualified kotlinx.serialization JSON tree type or builder, plus calls
 * to `parseToJsonElement`. It skips imports so `@Suppress("NoRawJson")` can exempt a declaration that handles an externally
 * defined JSON format while leaving the rest of the file checked.
 */
class NoRawJson(
    config: Config
) : Rule(config, "JSON is read and written as @Serializable classes, not as a tree of JsonElement.") {
    private var imported = emptyMap<String, String>()

    override fun visitKtFile(file: KtFile) {
        imported = file.importDirectives.flatMap(::names).toMap()
        super.visitKtFile(file)
    }

    override fun visitSimpleNameExpression(expression: KtSimpleNameExpression) {
        super.visitSimpleNameExpression(expression)
        val name = imported[expression.getReferencedName()] ?: return
        if (!qualified(expression) && expression.getParentOfType<KtImportDirective>(true) == null) {
            found(expression, "$name is kotlinx.serialization's JSON tree.")
        }
    }

    override fun visitUserType(type: KtUserType) {
        super.visitUserType(type)
        val name = type.text.substringBefore('<')
        if (name in TREE) {
            found(type, "$name is kotlinx.serialization's JSON tree.")
        }
    }

    override fun visitDotQualifiedExpression(expression: KtDotQualifiedExpression) {
        super.visitDotQualifiedExpression(expression)
        val selector = expression.selectorExpression
        val called = (selector as? KtCallExpression)?.calleeExpression ?: selector
        val name = expression.receiverExpression.text + "." + called?.text
        if (name in TREE && expression.getParentOfType<KtImportDirective>(true) == null) {
            found(expression, "$name is kotlinx.serialization's JSON tree.")
        }
    }

    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        if (expression.calleeExpression?.text == PARSE) {
            found(expression, "$PARSE reads JSON as a tree.")
        }
    }

    private fun names(directive: KtImportDirective): List<Pair<String, String>> {
        val name = directive.importedFqName?.asString() ?: return emptyList()
        return when {
            directive.isAllUnder && name == PACKAGE -> TREE.map { it.substringAfterLast('.') to it }
            name in TREE -> listOf((directive.aliasName ?: name.substringAfterLast('.')) to name)
            else -> emptyList()
        }
    }

    private fun qualified(expression: KtSimpleNameExpression): Boolean {
        val parent = expression.parent
        val selects = (parent as? KtCallExpression ?: expression).let { (it.parent as? KtDotQualifiedExpression)?.selectorExpression === it }
        return selects || (parent as? KtUserType)?.qualifier != null || expression.getParentOfType<KtPackageDirective>(true) != null
    }

    private fun found(element: KtElement, message: String) {
        report(Finding(Entity.from(element), "$message Decode a @Serializable class instead."))
    }
}

private const val PARSE = "parseToJsonElement"

private const val PACKAGE = "kotlinx.serialization.json"

private val TREE =
    listOf("JsonObject", "JsonElement", "JsonArray", "JsonPrimitive", "buildJsonObject", "buildJsonArray")
        .map { "$PACKAGE.$it" }
        .toSet()
