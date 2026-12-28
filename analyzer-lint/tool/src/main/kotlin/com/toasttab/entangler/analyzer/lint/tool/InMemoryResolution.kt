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

package com.toasttab.entangler.analyzer.lint.tool

import com.intellij.mock.MockApplication
import com.intellij.openapi.application.ApplicationManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiMethod
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaPlatformInterface
import org.jetbrains.kotlin.analysis.api.projectStructure.KaDanglingFileModule
import org.jetbrains.kotlin.analysis.api.projectStructure.explicitModule
import org.jetbrains.kotlin.asJava.classes.KtLightClass
import org.jetbrains.kotlin.asJava.elements.KtLightElement
import org.jetbrains.kotlin.asJava.getRepresentativeLightMethod
import org.jetbrains.kotlin.idea.references.mainReference
import org.jetbrains.kotlin.psi.KtCallElement
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtConstructor
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtReferenceExpression
import org.jetbrains.uast.kotlin.BaseKotlinUastResolveProviderService
import org.jetbrains.uast.kotlin.FirKotlinUastResolveProviderService
import org.jetbrains.uast.kotlin.getContainingLightClass
import org.jetbrains.uast.kotlin.getMaybeLightElement
import org.jetbrains.uast.kotlin.psi.UastFakeSourceLightMethod

/**
 * UAST converts Kotlin declarations to their Java equivalents only in source modules. An in-memory file has its own module, so
 * checks expecting Java can get Kotlin declarations instead.
 */
internal class InMemoryResolution(
    private val stock: FirKotlinUastResolveProviderService
) : FirKotlinUastResolveProviderService by stock {
    override fun resolveToDeclaration(ktExpression: KtExpression): PsiElement? {
        if (ktExpression is KtCallExpression) {
            return resolveCall(ktExpression)
        }
        val resolved = stock.resolveToDeclaration(ktExpression)
        return when {
            resolved is KtDeclaration && inMemory(resolved) -> resolved.getMaybeLightElement(ktExpression) ?: resolved

            resolved is KtLightClass && ktExpression is KtReferenceExpression && inMemory(resolved.kotlinOrigin) ->
                constructor(ktExpression) ?: resolved

            else -> resolved
        }
    }

    override fun resolveCall(ktElement: KtElement): PsiMethod? =
        stock.resolveCall(ktElement) ?: hidden(ktElement)

    private fun constructor(reference: KtReferenceExpression): PsiElement? =
        (reference.mainReference.resolve() as? KtConstructor<*>)?.takeIf(::inMemory)?.getMaybeLightElement(reference)

    private fun hidden(call: KtElement): PsiMethod? {
        val callee = if (call is KtCallElement) call.calleeExpression else call
        val function = callee?.mainReference?.resolve() as? KtFunction ?: return null
        if (!inMemory(function) || (!function.isLocal && function.getRepresentativeLightMethod() != null)) {
            return null
        }
        return getContainingLightClass(function)?.let { UastFakeSourceLightMethod(function, it) }
    }

    @OptIn(KaExperimentalApi::class, KaPlatformInterface::class)
    private fun inMemory(element: PsiElement?): Boolean =
        element !is KtLightElement<*, *> && (element?.containingFile as? KtFile)?.explicitModule is KaDanglingFileModule

    companion object {
        /** Call only after lint creates an environment. Until then the UAST service is unavailable and installation silently does nothing. */
        @Synchronized
        fun install() {
            val application = ApplicationManager.getApplication() as? MockApplication ?: return
            val current = application.getService(FirKotlinUastResolveProviderService::class.java)
            if (current == null || current is InMemoryResolution) {
                return
            }
            val ours = InMemoryResolution(current)
            listOf(BaseKotlinUastResolveProviderService::class.java, FirKotlinUastResolveProviderService::class.java).forEach {
                application.picoContainer.unregisterComponent(it.name)
                application.picoContainer.registerComponentInstance(it.name, ours)
            }
        }
    }
}
