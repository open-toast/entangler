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
import org.jetbrains.kotlin.asJava.KotlinAsJavaSupport
import org.jetbrains.kotlin.config.KotlinCompilerVersion
import java.lang.reflect.Field

internal class Leftovers(
    private val sessionCaches: List<String>,
    private val lightClassCaches: List<String>
) {
    /**
     * Wait until no analysis is running in [project]. Clearing the caches for one request also clears entries other
     * requests may still need.
     */
    @OptIn(KaImplementationDetail::class, KaPlatformInterface::class)
    fun clear(project: Project): Boolean {
        val kept =
            listOfNotNull(
                attempt("sessions") {
                    val storage = read(project.getService(sessionCache()), "getStorage")
                    DANGLING.forEach { call(read(storage, it), "clear") }
                    KaSessionProvider.getInstance(project).clearCaches()
                },
                attempt("resolution scopes") { cache(KaResolutionScopeProvider.getInstance(project), "resolutionScopeCache").invalidateAll() },
                attempt("package providers") {
                    cache(KotlinPackageProviderFactory.getInstance(project), "packageProviderCache").invalidateAll()
                },
                attempt("light classes") {
                    lightClassCaches(KotlinAsJavaSupport.getInstance(project), lightClassCaches).forEach { call(it, "invalidateAll") }
                },
                attempt("resolved references") {
                    ResolveCache.getInstance(project).clearCache(true)
                    ResolveCache.getInstance(project).clearCache(false)
                },
            )
        if (kept.isNotEmpty() && System.getProperties().putIfAbsent("$TOLD${KotlinCompilerVersion.VERSION}", "") == null) {
            System.err.println(
                "entangler: the Kotlin compiler ${KotlinCompilerVersion.VERSION} keeps ${kept.joinToString(
                    "; "
                )}, so its sessions are closed after each request"
            )
        }
        return kept.isEmpty()
    }

    private fun sessionCache(): Class<*> =
        sessionCaches.firstNotNullOfOrNull { runCatching { Class.forName(it, false, Leftovers::class.java.classLoader) }.getOrNull() }
            ?: error("none of $sessionCaches")

    private fun cache(owner: Any, name: String): Cache<*, *> =
        checkNotNull(field(owner, name) as? Cache<*, *>) { "no cache named $name in ${owner.javaClass.name}" }

    private inline fun attempt(what: String, action: () -> Unit): String? =
        try {
            action()
            null
        } catch (failure: Throwable) {
            "a finished request's $what in a way that is not known here ($failure)"
        }

    companion object {
        val KNOWN = Leftovers(SESSION_CACHES, LIGHT_CLASS_CACHES)

        fun lightClassCaches(support: Any, names: List<String>): List<Any> {
            val caches = names.mapNotNull { field(support, it) }
            val declared = fields(support).filter { it.type.simpleName.contains("Cache") }.map { it.name }
            check(caches.isNotEmpty() || declared.isEmpty()) { "none of $names among $declared in ${support.javaClass.name}" }
            return caches
        }

        private fun fields(owner: Any): List<Field> =
            generateSequence<Class<*>>(owner.javaClass) { it.superclass }.flatMap { it.declaredFields.asSequence() }.toList()

        private fun field(owner: Any, name: String): Any? =
            fields(owner).firstOrNull { it.name == name }?.apply { isAccessible = true }?.get(owner)

        private fun read(owner: Any, getter: String): Any =
            checkNotNull(call(owner, getter)) { "nothing from $getter of ${owner.javaClass.name}" }

        private fun call(owner: Any, name: String): Any? {
            val method = owner.javaClass.methods.firstOrNull { it.name == name && it.parameterTypes.all { type -> type == String::class.java } }
            return checkNotNull(method) { "no $name in ${owner.javaClass.name}" }.invoke(owner, *Array(method.parameterCount) { REASON })
        }
    }
}

private const val REASON = "a request finished"
private const val TOLD = "entangler.leftovers.told."
private const val SESSIONS = "org.jetbrains.kotlin.analysis.low.level.api.fir.sessions"
private val SESSION_CACHES = listOf("$SESSIONS.cache.LLFirSessionCache", "$SESSIONS.LLFirSessionCache")
private val DANGLING = listOf("getDanglingFileSessionCache", "getUnstableDanglingFileSessionCache")
private val LIGHT_CLASS_CACHES = listOf("moduleBasedLightClassCache", "moduleBasedPsiLightClassCache")
