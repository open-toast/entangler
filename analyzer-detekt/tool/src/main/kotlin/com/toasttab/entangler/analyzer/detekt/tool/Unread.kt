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

import com.intellij.openapi.vfs.StandardFileSystems
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.search.GlobalSearchScope
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/**
 * The jar file system caches a jar as empty if the first attempt to open it fails. A refresh during setup can also leave
 * [libraries] and the compiler looking at different copies of the jar, so every name in it appears unresolved.
 */
internal fun unread(classpath: List<String>, libraries: List<GlobalSearchScope>): String? {
    val jars = VirtualFileManager.getInstance().getFileSystem(StandardFileSystems.JAR_PROTOCOL)
    return classpath
        .asSequence()
        .filter { it.endsWith(JAR) && File(it).isFile }
        .firstNotNullOfOrNull { jar ->
            val root = jars.findFileByPath("$jar!/")
            when {
                root == null -> unopened(jar)
                libraries.none { it.contains(root) } -> "$jar, a jar of the classpath, was read again while the compiler session was built"
                else -> null
            }
        }
}

private fun unopened(jar: String): String? {
    val entries =
        try {
            ZipFile(jar).use { it.size() }
        } catch (failure: IOException) {
            return "$jar, a jar of the classpath, cannot be read: ${failure.message}"
        }
    return "$jar, a jar of the classpath, could not be read when the compiler session was built".takeIf { entries > 0 }
}

private const val JAR = ".jar"
