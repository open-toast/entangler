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

package com.toasttab.entangler.analyzer.detekt.tool

import com.intellij.openapi.module.Module
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.GlobalSearchScope
import com.toasttab.entangler.analyzer.detekt.settings.DetektSource
import org.jetbrains.kotlin.config.KotlinCompilerVersion
import org.jetbrains.kotlin.load.kotlin.PackagePartClassUtils
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.WeakHashMap
import kotlin.io.path.isDirectory

/**
 * When a top-level Kotlin function changes signature, the compiler can treat the source and compiled versions as overloads
 * and resolve calls to the stale one.
 */
internal class Superseded(
    libraries: List<Any>,
    classpath: List<String>
) {
    private val directories = classpath.filter { Path.of(it).isDirectory() }.map { "${it.trimEnd('/')}/" }
    private val known = Collections.synchronizedMap(WeakHashMap<DetektSource, String>())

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
     * Rebuild the setup on a false return. Changing the filter alone can leave cached lookups that reflect the old
     * classpath visibility.
     */
    fun read(sources: List<DetektSource>, copies: Set<String>): Boolean {
        val next = sources.mapNotNullTo(HashSet()) { source -> known.getOrPut(source) { facade(source) }.takeIf { it.isNotEmpty() } }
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

private fun facade(source: DetektSource): String {
    if (MULTIFILE.containsMatchIn(source.content)) {
        return ""
    }
    val named = FILE_NAME.find(source.content)?.groupValues?.get(1)
    val name = named ?: PackagePartClassUtils.getFilePartShortName(source.relPath.substringAfterLast('/'))
    val directory = PACKAGE.find(source.content)?.groupValues?.get(1)?.replace("`", "")?.replace('.', '/')
    return if (directory == null) name else "$directory/$name"
}

private const val CLASS = "class"
private const val JAR_ROOT = "!/"
private const val TOLD = "entangler.superseded.told."
private val PACKAGE = Regex("""^\s*package\s+([\w.`]+)""", RegexOption.MULTILINE)
private val FILE_NAME = Regex("""@file\s*:[^\n]*?JvmName\s*\(\s*(?:name\s*=\s*)?"([^"]+)"""")
private val MULTIFILE = Regex("""@file\s*:[^\n]*?JvmMultifileClass""")
