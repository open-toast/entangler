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

import com.intellij.openapi.module.Module
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.GlobalSearchScope
import org.jetbrains.kotlin.config.KotlinCompilerVersion
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory

/**
 * When a source function's signature changes, the compiler treats its compiled copy as an overload. A call can still
 * resolve to the old signature unless the compiled facade is hidden in every directory on [classpath].
 */
internal class Superseded(
    libraries: List<Any>,
    classpath: List<String>
) {
    private val directories = classpath.filter { Path.of(it).isDirectory() }.map { "${it.trimEnd('/')}/" }

    @Volatile
    private var facades = emptySet<String>()

    @Volatile
    private var names = emptySet<String>()

    @Volatile
    private var copies = emptySet<String>()
    private var read = false

    val blind: Boolean

    init {
        val scopes =
            libraries.sumOf { library ->
                generateSequence<Class<*>>(library.javaClass) { it.superclass }
                    .flatMap { it.declaredFields.asSequence() }
                    .filter { !Modifier.isStatic(it.modifiers) && GlobalSearchScope::class.java.isAssignableFrom(it.type) }
                    .onEach { field ->
                        field.isAccessible = true
                        field.set(library, Without(field.get(library) as GlobalSearchScope))
                    }
                    .count()
            }
        blind = libraries.isNotEmpty() && scopes == 0
        if (blind && System.getProperties().putIfAbsent("$TOLD${KotlinCompilerVersion.VERSION}", "") == null) {
            System.err.println(
                "entangler: the Kotlin compiler ${KotlinCompilerVersion.VERSION} keeps what its libraries are searched through in a " +
                    "way that is not known here, so a call can resolve to the compiled copy of a function a source file declares"
            )
        }
    }

    /**
     * Rebuild the setup if this returns false. Changing which classes are visible won't invalidate lookups the compiler
     * has already cached.
     */
    fun read(tops: Set<String>, copies: Set<String>): Boolean {
        val next = tops
        if (next != facades || copies != this.copies) {
            val differing = next - facades + (facades - next)
            if (read && (copies != this.copies || differing.any { facade -> directories.any { Files.exists(Path.of("$it$facade.class")) } })) {
                return false
            }
            names = next.mapTo(HashSet()) { it.substringAfterLast('/') }
            facades = next
            this.copies = copies
        }
        read = true
        return true
    }

    private fun hides(file: VirtualFile): Boolean {
        if (file.extension != CLASS) {
            return false
        }
        val path = file.path
        if (file.nameWithoutExtension in names &&
            directories.any { path.startsWith(it) && path.substring(it.length).removeSuffix(".$CLASS") in facades }
        ) {
            return true
        }
        val held = copies
        if (held.isEmpty()) {
            return false
        }
        val inside = path.substringAfter(JAR_ROOT, "").ifEmpty { directories.firstOrNull(path::startsWith)?.let { path.substring(it.length) } }
        val named = inside?.removeSuffix(".$CLASS") ?: return false
        return named in held || named.substringBefore('$') in held
    }

    private inner class Without(
        private val all: GlobalSearchScope
    ) : GlobalSearchScope(all.project) {
        override fun contains(file: VirtualFile): Boolean =
            all.contains(file) && !hides(file)

        override fun isSearchInModuleContent(aModule: Module): Boolean =
            all.isSearchInModuleContent(aModule)

        override fun isSearchInLibraries(): Boolean =
            all.isSearchInLibraries
    }
}

private const val CLASS = "class"
private const val JAR_ROOT = "!/"
private const val TOLD = "entangler.superseded.told."
