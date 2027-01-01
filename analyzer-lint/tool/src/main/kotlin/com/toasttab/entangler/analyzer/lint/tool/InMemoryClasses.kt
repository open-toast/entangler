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

import com.intellij.openapi.extensions.LoadingOrder
import com.intellij.openapi.project.Project
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiElementFinder
import com.intellij.psi.PsiPackage
import com.intellij.psi.search.GlobalSearchScope
import org.jetbrains.kotlin.analysis.api.KaPlatformInterface
import org.jetbrains.kotlin.analysis.api.platform.declarations.KotlinDeclarationProviderFactory
import org.jetbrains.kotlin.asJava.findFacadeClass
import org.jetbrains.kotlin.asJava.toLightClass
import org.jetbrains.kotlin.fileClasses.JvmFileClassUtil
import org.jetbrains.kotlin.fileClasses.javaFileFacadeFqName
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtEnumEntry
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.resolve.jvm.KotlinFinderMarker
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Set [files] before each run and clear them afterwards, both while no analysis is running. The project shares one finder
 * across runs. The Kotlin finder marker keeps the compiler from using this finder for Java lookups.
 */
internal class InMemoryClasses private constructor(
    private val project: Project
) : PsiElementFinder(),
    KotlinFinderMarker {
    private var declared: Map<String, KtClassOrObject> = emptyMap()
    private var facades: Map<String, KtFile> = emptyMap()
    private var parts: List<KtFile> = emptyList()

    var files: List<KtFile> = emptyList()
        set(value) {
            val before = declared.keys + facades.keys
            field = value
            declared = classes(value)
            facades = value.associateBy { it.javaFileFacadeFqName.asString() }
            forget(before + declared.keys + facades.keys)
            list(value.filter { JvmFileClassUtil.getFileClassInfoNoResolve(it).withJvmMultifileClass })
        }

    override fun findClass(qualifiedName: String, scope: GlobalSearchScope): PsiClass? =
        declared[qualifiedName]?.toLightClass() ?: facades[qualifiedName]?.findFacadeClass() ?: synthetic(qualifiedName)

    override fun findClasses(qualifiedName: String, scope: GlobalSearchScope): Array<PsiClass> =
        findClass(qualifiedName, scope)?.let { arrayOf(it) } ?: PsiClass.EMPTY_ARRAY

    override fun getClasses(psiPackage: PsiPackage, scope: GlobalSearchScope): Array<PsiClass> =
        files
            .filter { it.packageFqName.asString() == psiPackage.qualifiedName }
            .flatMap { source ->
                source.declarations.filterIsInstance<KtClassOrObject>().mapNotNull { it.toLightClass() } +
                    listOfNotNull(source.findFacadeClass())
            }
            .toTypedArray()

    override fun getClassNames(psiPackage: PsiPackage, scope: GlobalSearchScope): Set<String> =
        getClasses(psiPackage, scope).mapNotNullTo(mutableSetOf()) { it.name }

    private fun synthetic(qualifiedName: String): PsiClass? =
        declared[qualifiedName.substringBeforeLast('.', "")]
            ?.toLightClass()
            ?.findInnerClassByName(qualifiedName.substringAfterLast('.'), false)

    private fun classes(sources: List<KtFile>): Map<String, KtClassOrObject> {
        val found = mutableMapOf<String, KtClassOrObject>()

        fun take(declarations: List<Any>) {
            declarations.filterIsInstance<KtClassOrObject>().filter { it !is KtEnumEntry }.forEach { type ->
                type.fqName?.asString()?.let { found.putIfAbsent(it, type) }
                take(type.declarations)
            }
        }
        sources.forEach { take(it.declarations) }
        return found
    }

    /**
     * The project caches lookups for [names] until a project file changes. In-memory edits leave that cache intact, and the
     * project exposes no way to clear it without reflection.
     */
    private fun forget(names: Set<String>) {
        try {
            val facade = JavaPsiFacade.getInstance(project)
            val byScope = facade.javaClass.getDeclaredField(FOUND_CLASSES).apply { isAccessible = true }.get(facade) as Map<*, *>
            byScope.values.filterIsInstance<MutableMap<*, *>>().forEach { found ->
                found.keys.removeIf { it is String && (it in names || it.substringBeforeLast('.', "") in names) }
            }
        } catch (failure: Exception) {
            if (reported.compareAndSet(false, true)) {
                System.err.println("entangler: classes found by name stay cached between requests: $failure")
            }
        }
    }

    /**
     * The package index covers only source roots. Unless each in-memory part of a multifile class is added to the index,
     * lint can't resolve its top-level functions and properties.
     */
    @OptIn(KaPlatformInterface::class)
    private fun list(listed: List<KtFile>) {
        if (listed.isEmpty() && parts.isEmpty()) {
            return
        }
        try {
            val factory = KotlinDeclarationProviderFactory.getInstance(project)
            val index = factory.javaClass.getDeclaredMethod(INDEX).apply { isAccessible = true }.invoke(factory)

            @Suppress("UNCHECKED_CAST")
            val byPackage = index.javaClass.getMethod(FACADE_FILES).invoke(index) as MutableMap<FqName, MutableSet<KtFile>>
            parts.forEach { byPackage[it.packageFqName]?.remove(it) }
            listed.forEach { byPackage.getOrPut(it.packageFqName) { mutableSetOf() } += it }
            parts = listed
        } catch (failure: Exception) {
            if (unlisted.compareAndSet(false, true)) {
                System.err.println("entangler: lint is given no top-level declaration of a file of a class several files make up: $failure")
            }
        }
    }

    companion object {
        private val reported = AtomicBoolean()
        private val unlisted = AtomicBoolean()

        fun of(project: Project): InMemoryClasses {
            val point = EP.getPoint(project)
            return point.extensionList.filterIsInstance<InMemoryClasses>().firstOrNull()
                ?: InMemoryClasses(project).also { point.registerExtension(it, LoadingOrder.FIRST, project) }
        }
    }
}

private const val FOUND_CLASSES = "myClassCache"
private const val INDEX = "getIndex"
private const val FACADE_FILES = "getFacadeFileMap"
