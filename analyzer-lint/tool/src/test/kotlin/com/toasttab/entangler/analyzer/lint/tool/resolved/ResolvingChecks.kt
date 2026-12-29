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

package com.toasttab.entangler.analyzer.lint.tool.resolved

import com.android.tools.lint.checks.DesugaredMethodLookup
import com.android.tools.lint.client.api.IssueRegistry
import com.android.tools.lint.client.api.UElementHandler
import com.android.tools.lint.client.api.Vendor
import com.android.tools.lint.detector.api.CURRENT_API
import com.android.tools.lint.detector.api.Category
import com.android.tools.lint.detector.api.Detector
import com.android.tools.lint.detector.api.Implementation
import com.android.tools.lint.detector.api.Issue
import com.android.tools.lint.detector.api.JavaContext
import com.android.tools.lint.detector.api.Scope
import com.android.tools.lint.detector.api.Severity
import com.android.tools.lint.detector.api.SourceCodeScanner
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiField
import com.intellij.psi.PsiLocalVariable
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiParameter
import com.intellij.psi.search.GlobalSearchScope
import org.jetbrains.uast.UCallExpression
import org.jetbrains.uast.UClass
import org.jetbrains.uast.UElement
import org.jetbrains.uast.ULiteralExpression
import org.jetbrains.uast.USimpleNameReferenceExpression

private const val PROBED = "probed"
private const val DEFAULTS = "DefaultImpls"

private fun kind(declaration: PsiElement?): String =
    when (declaration) {
        null -> "nothing"
        is PsiMethod -> if (declaration.isConstructor) "a constructor" else "a method"
        is PsiField -> "a field"
        is PsiParameter -> "a parameter"
        is PsiLocalVariable -> "a local variable"
        is PsiClass -> "a class"
        else -> "Kotlin syntax"
    }

class ResolvesNames :
    Detector(),
    SourceCodeScanner {
    override fun getApplicableUastTypes(): List<Class<out UElement>> =
        listOf(USimpleNameReferenceExpression::class.java, UCallExpression::class.java)

    override fun createUastHandler(context: JavaContext): UElementHandler =
        object : UElementHandler() {
            override fun visitSimpleNameReferenceExpression(node: USimpleNameReferenceExpression) {
                tell(node, node.identifier, node.resolve())
            }

            override fun visitCallExpression(node: UCallExpression) {
                tell(node, node.sourcePsi?.text.orEmpty().substringBefore('(') + "()", node.resolve())
            }

            private fun tell(node: UElement, name: String, declaration: PsiElement?) {
                if (name.startsWith(PROBED, ignoreCase = true)) {
                    context.report(RESOLVES_NAMES, node, context.getLocation(node), "$name is ${kind(declaration)}")
                }
            }
        }
}

class FollowsSupertypes :
    Detector(),
    SourceCodeScanner {
    override fun getApplicableUastTypes(): List<Class<out UElement>> =
        listOf(UClass::class.java)

    override fun createUastHandler(context: JavaContext): UElementHandler =
        object : UElementHandler() {
            override fun visitClass(node: UClass) {
                val name = node.qualifiedName?.takeIf { node.sourcePsi != null && it.startsWith(PROBED, ignoreCase = true) } ?: return
                val named = context.evaluator.findClass(name)
                val chain = generateSequence(named) { it.superClass }.mapNotNull { it.name }.toList()
                val runs = named != null && context.evaluator.implementsInterface(named, Runnable::class.java.name, false)
                val defaults = context.evaluator.findClass("$name.$DEFAULTS") != null
                val told = "${chain.joinToString(" > ")}, runs $runs, defaults $defaults, beside ${beside(node)}"
                context.report(FOLLOWS_SUPERTYPES, node, context.getNameLocation(node), told)
            }

            private fun beside(node: UClass): List<String> {
                val project = node.javaPsi.project
                val packaged = JavaPsiFacade.getInstance(project).findPackage(context.uastFile?.packageName.orEmpty()) ?: return emptyList()
                val listed = packaged.getClasses(GlobalSearchScope.allScope(project)).mapNotNull { it.name }
                return listed.filter { it != node.name && packaged.containsClassNamed(it) }.sorted()
            }
        }
}

class NamesDesugared :
    Detector(),
    SourceCodeScanner {
    override fun getApplicableUastTypes(): List<Class<out UElement>> =
        listOf(ULiteralExpression::class.java)

    override fun createUastHandler(context: JavaContext): UElementHandler =
        object : UElementHandler() {
            override fun visitLiteralExpression(node: ULiteralExpression) {
                val named = node.value as? String ?: return
                if (DesugaredMethodLookup.isDesugaredClass(named, context.sourceSetType, context.project)) {
                    context.report(NAMES_DESUGARED, node, context.getLocation(node), "$named is desugared")
                }
            }
        }
}

class ResolvingChecks : IssueRegistry() {
    override val api = CURRENT_API
    override val vendor = Vendor("entangler")
    override val issues = listOf(RESOLVES_NAMES, FOLLOWS_SUPERTYPES, NAMES_DESUGARED)
}

private val RESOLVES_NAMES = planted("ResolvesNames", ResolvesNames::class.java)
private val FOLLOWS_SUPERTYPES = planted("FollowsSupertypes", FollowsSupertypes::class.java)
private val NAMES_DESUGARED = planted("NamesDesugared", NamesDesugared::class.java)

private fun planted(id: String, detector: Class<out Detector>): Issue =
    Issue.create(
        id,
        id,
        "Planted to tell what a check is given of a file held in memory, and of what the build desugars.",
        Category.CORRECTNESS,
        5,
        Severity.ERROR,
        Implementation(detector, Scope.JAVA_FILE_SCOPE),
    )
