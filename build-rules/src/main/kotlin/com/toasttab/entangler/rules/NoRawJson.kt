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
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableDeclaration
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtForExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtIsExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtNullableType
import org.jetbrains.kotlin.psi.KtPackageDirective
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtSimpleNameExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtUserType
import org.jetbrains.kotlin.psi.KtWhenConditionIsPattern
import org.jetbrains.kotlin.psi.psiUtil.parents

/**
 * A rule that flags code that manually reads or builds a kotlinx.serialization JSON tree. It allows tree types in declarations
 * and type arguments, passing trees around, and converting between trees and a `@Serializable` class with
 * `decodeFromJsonElement` or `encodeToJsonElement`. It also allows `JsonNull`, `JsonObject(emptyMap())` and
 * `JsonArray(emptyList())` as parameter defaults or property initializers.
 *
 * The rule uses imports from `kotlinx.serialization.json` and fully qualified names to detect these uses:
 * - Reads through `jsonObject`, `jsonArray`, `jsonPrimitive`, `jsonNull`, `contentOrNull`, or `int`, `long`, `double`,
 *   `float`, `boolean` and their `OrNull` variants
 * - Type checks and casts with `is`, `as` or `as?` and `when` branches that match a tree type
 * - Calls to `JsonObject`, `JsonArray` or `JsonPrimitive` and uses of `JsonNull` as a value
 * - Calls to `buildJsonObject`, `buildJsonArray` and their builders' `put` and `add` functions
 * - Calls to `parseToJsonElement`
 * - Indexing, `for` loops and collection member access on a name or `this` when an enclosing declaration in the same file
 *   explicitly gives it a tree type
 *
 * The rule doesn't resolve types. It misses member access when the tree's type is inferred or declared in another file, when
 * the receiver is implicit or when the tree comes from a call. It also misses tree serializers passed to decoders.
 */
class NoRawJson(
    config: Config
) : Rule(config, "A JSON tree is carried, or converted to and from a @Serializable class. It is not picked apart or built by hand.") {
    private var imported = emptyMap<String, String>()
    private var named = emptySet<String>()

    override fun visitKtFile(file: KtFile) {
        imported = file.importDirectives.flatMap(::names).toMap()
        named = file.importDirectives.filterNot { it.isAllUnder }.mapNotNull { it.importedName?.asString() }.toSet()
        super.visitKtFile(file)
    }

    override fun visitSimpleNameExpression(expression: KtSimpleNameExpression) {
        super.visitSimpleNameExpression(expression)
        if (expression.parents.any { it is KtImportDirective || it is KtPackageDirective || it is KtUserType }) {
            return
        }
        val name = expression.getReferencedName()
        val call = (expression.parent as? KtCallExpression)?.takeIf { it.calleeExpression === expression }
        val use = call ?: expression
        val selected = selected(use)
        val receiver = receiver(use)
        val known =
            when {
                receiver?.text == PACKAGE -> name.takeIf { it in TYPES || it in BUILDERS }
                selected -> imported[name]?.takeIf { it in READERS || it in FILLERS }
                else -> imported[name]
            }
        val filled = known in FILLERS && (known !in SHORT || building(expression) || (name in named && !selected))
        when {
            name == PARSE && call != null -> found(call, "$PARSE reads text as a tree.", TYPED)
            known == null -> member(name, use, receiver)
            known in READERS && (selected || name in named) -> found(use, "$known reads into a JSON tree.", DECODE)
            known in BUILDERS || filled -> found(use, "$known builds a JSON tree by hand.", ENCODE)
            defaults(use) -> Unit
            known == NULL && !receives(expression) -> found(expression, "$NULL as a value is $NODE", ABSENT)
            known in NODES && call != null -> found(call, "$known(...) builds a JSON tree by hand.", ENCODE)
        }
    }

    override fun visitIsExpression(expression: KtIsExpression) {
        super.visitIsExpression(expression)
        checked(expression, expression.typeReference)
    }

    override fun visitBinaryWithTypeRHSExpression(expression: KtBinaryExpressionWithTypeRHS) {
        super.visitBinaryWithTypeRHSExpression(expression)
        checked(expression, expression.right)
    }

    override fun visitWhenConditionIsPattern(condition: KtWhenConditionIsPattern) {
        super.visitWhenConditionIsPattern(condition)
        checked(condition, condition.typeReference)
    }

    override fun visitArrayAccessExpression(expression: KtArrayAccessExpression) {
        super.visitArrayAccessExpression(expression)
        if (expression.arrayExpression?.let(::tree) == true) {
            found(expression, "An index reads into a JSON tree.", DECODE)
        }
    }

    override fun visitForExpression(expression: KtForExpression) {
        super.visitForExpression(expression)
        val range = expression.loopRange
        if (range != null && tree(range)) {
            found(range, "A loop reads into a JSON tree.", DECODE)
        }
    }

    private fun names(directive: KtImportDirective): List<Pair<String, String>> {
        val name = directive.importedFqName?.asString() ?: return emptyList()
        val short = name.substringAfterLast('.')
        return when {
            directive.isAllUnder && name == PACKAGE -> LIBRARY.map { it to it }
            name == "$PACKAGE.$short" && short in LIBRARY -> listOf((directive.aliasName ?: short) to short)
            else -> emptyList()
        }
    }

    private fun checked(element: KtElement, type: KtTypeReference?) {
        val name = type?.let(::type) ?: return
        found(element, "A check or cast to $name reads into a JSON tree.", DECODE)
    }

    private fun type(reference: KtTypeReference): String? {
        val element = reference.typeElement
        val user = (element as? KtNullableType)?.innerType as? KtUserType ?: element as? KtUserType ?: return null
        val name = user.referencedName ?: return null
        val full = user.qualifier != null
        return if (full) name.takeIf { user.text == "$PACKAGE.$name" && it in TYPES } else imported[name]?.takeIf { it in TYPES }
    }

    private fun member(name: String, use: KtExpression, receiver: KtExpression?) {
        if (name in MEMBERS && receiver != null && tree(receiver)) {
            found(use, "$name reads into a JSON tree.", DECODE)
        }
    }

    private fun tree(expression: KtExpression): Boolean =
        when (expression) {
            is KtThisExpression -> expression.getLabelName() == null && extended(expression)?.let(::type) != null
            is KtSimpleNameExpression -> !selected(expression) && declared(expression)?.let(::type) != null
            else -> false
        }

    private fun extended(expression: KtThisExpression): KtTypeReference? =
        when (val owner = expression.parents.firstOrNull { it is KtNamedFunction || it is KtProperty || it is KtClassOrObject }) {
            is KtNamedFunction -> owner.receiverTypeReference
            is KtProperty -> owner.receiverTypeReference
            else -> null
        }

    private fun declared(expression: KtSimpleNameExpression): KtTypeReference? {
        val name = expression.getReferencedName()
        val before = { property: KtProperty -> property.name == name && property.textOffset < expression.textOffset }
        val declaration =
            expression.parents.firstNotNullOfOrNull { scope ->
                when (scope) {
                    is KtFunction -> scope.valueParameters.firstOrNull { it.name == name }
                    is KtBlockExpression -> scope.statements.filterIsInstance<KtProperty>().lastOrNull(before)
                    is KtClassOrObject -> members(scope).firstOrNull { it.name == name }
                    is KtFile -> scope.declarations.filterIsInstance<KtProperty>().firstOrNull { it.name == name }
                    else -> null
                }
            }
        return declaration?.typeReference
    }

    private fun members(owner: KtClassOrObject): List<KtCallableDeclaration> =
        owner.primaryConstructorParameters + owner.declarations.filterIsInstance<KtProperty>()

    private fun selected(expression: KtExpression): Boolean =
        when (val parent = expression.parent) {
            is KtQualifiedExpression -> parent.selectorExpression === expression
            is KtCallableReferenceExpression -> parent.callableReference === expression
            else -> false
        }

    private fun receiver(expression: KtExpression): KtExpression? =
        when (val parent = expression.parent) {
            is KtQualifiedExpression -> parent.receiverExpression.takeIf { parent.selectorExpression === expression }
            else -> null
        }

    private fun receives(expression: KtExpression): Boolean =
        when (val parent = expression.parent) {
            is KtQualifiedExpression -> parent.receiverExpression === expression
            is KtCallableReferenceExpression -> parent.receiverExpression === expression
            else -> false
        }

    private fun defaults(expression: KtExpression): Boolean {
        val parent = expression.parent
        val empty = expression !is KtCallExpression || expression.valueArguments.singleOrNull()?.text in EMPTY
        val default = (parent as? KtParameter)?.defaultValue === expression || (parent as? KtProperty)?.initializer === expression
        return empty && default
    }

    private fun building(expression: KtExpression): Boolean =
        expression.parents.filterIsInstance<KtCallExpression>().any { imported[it.calleeExpression?.text.orEmpty()] in NESTS }

    private fun found(element: KtElement, message: String, instead: String) {
        report(Finding(Entity.from(element), "$message $instead"))
    }
}

private const val PARSE = "parseToJsonElement"

private const val PACKAGE = "kotlinx.serialization.json"

private const val NULL = "JsonNull"

private const val DECODE = "Pass the tree along, or decode it into a @Serializable class with decodeFromJsonElement and read that."

private const val ENCODE = "Write a @Serializable class and encode it, with encodeToJsonElement where a tree is needed."

private const val NODE = "a node of a JSON tree, read or built by hand."

private const val ABSENT = "Leave null to the @Serializable class the tree is decoded into or encoded from."

private const val TYPED = "Decode the text into a @Serializable class, which may keep a part it does not read as a JsonElement."

private val EMPTY = setOf("emptyMap()", "emptyList()")

private val NODES = setOf("JsonObject", "JsonArray", "JsonPrimitive")

private val TYPES = NODES + setOf("JsonElement", NULL)

private val BUILDERS = setOf("buildJsonObject", "buildJsonArray")

private val SHORT = setOf("put", "add", "addAll")

private val FILLERS = SHORT + setOf("putJsonObject", "putJsonArray", "addJsonObject", "addJsonArray")

private val NUMBERS = listOf("int", "long", "double", "float", "boolean").flatMap { listOf(it, it + "OrNull") }

private val NESTS = BUILDERS + FILLERS - SHORT

private val READERS = setOf("jsonObject", "jsonArray", "jsonPrimitive", "jsonNull", "contentOrNull") + NUMBERS

private val LIBRARY = TYPES + BUILDERS + FILLERS + READERS

private val MEMBERS =
    setOf(
        "get",
        "getValue",
        "getOrDefault",
        "getOrElse",
        "containsKey",
        "keys",
        "values",
        "entries",
        "content",
        "isString",
        "forEach",
        "map",
        "mapNotNull",
        "flatMap",
        "filter",
        "first",
        "firstOrNull",
        "single",
        "singleOrNull"
    )
