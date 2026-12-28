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

package com.toasttab.entangler.analyzer.shared

import com.github.benmanes.caffeine.cache.Cache
import com.intellij.openapi.project.Project
import com.intellij.psi.impl.source.resolve.ResolveCache
import org.jetbrains.kotlin.analysis.api.KaImplementationDetail
import org.jetbrains.kotlin.analysis.api.KaPlatformInterface
import org.jetbrains.kotlin.analysis.api.platform.packages.KotlinPackageProviderFactory
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KaResolutionScopeProvider
import org.jetbrains.kotlin.analysis.api.session.KaSessionProvider
import org.jetbrains.kotlin.analysis.low.level.api.fir.LLFirInternals
import org.jetbrains.kotlin.analysis.low.level.api.fir.sessions.cache.LLFirSessionCache
import org.jetbrains.kotlin.asJava.KotlinAsJavaSupport
import java.util.concurrent.ConcurrentHashMap

internal object Leftovers {
    private val reported = ConcurrentHashMap.newKeySet<String>()

    /** Wait until no analysis is running in [project]. Clearing the caches for one request also clears entries other requests may still need. */
    @OptIn(KaImplementationDetail::class, KaPlatformInterface::class, LLFirInternals::class)
    fun clear(project: Project) {
        attempt("sessions") {
            val storage = LLFirSessionCache.getInstance(project).storage
            storage.danglingFileSessionCache.clear()
            storage.unstableDanglingFileSessionCache.clear()
            KaSessionProvider.getInstance(project).clearCaches()
        }
        attempt("resolution scopes") { cache(KaResolutionScopeProvider.getInstance(project), "resolutionScopeCache").invalidateAll() }
        attempt("package providers") { cache(KotlinPackageProviderFactory.getInstance(project), "packageProviderCache").invalidateAll() }
        attempt("light classes") {
            val support = KotlinAsJavaSupport.getInstance(project)
            val caches = LIGHT_CLASS_CACHES.mapNotNull { field(support, it) }
            check(caches.isNotEmpty()) { "none of $LIGHT_CLASS_CACHES in ${support.javaClass.name}" }
            caches.forEach { it.javaClass.getMethod("invalidateAll").invoke(it) }
        }
        attempt("resolved references") {
            ResolveCache.getInstance(project).clearCache(true)
            ResolveCache.getInstance(project).clearCache(false)
        }
    }

    private fun cache(owner: Any, name: String): Cache<*, *> =
        checkNotNull(field(owner, name) as? Cache<*, *>) { "no cache named $name in ${owner.javaClass.name}" }

    private fun field(owner: Any, name: String): Any? =
        generateSequence<Class<*>>(owner.javaClass) { it.superclass }
            .firstNotNullOfOrNull { type -> type.declaredFields.firstOrNull { it.name == name } }
            ?.apply { isAccessible = true }
            ?.get(owner)

    private inline fun attempt(what: String, action: () -> Unit) {
        try {
            action()
        } catch (failure: Throwable) {
            if (reported.add(what)) {
                System.err.println("entangler: a finished request's $what stay cached: $failure")
            }
        }
    }
}

private val LIGHT_CLASS_CACHES = listOf("moduleBasedLightClassCache", "moduleBasedPsiLightClassCache")
