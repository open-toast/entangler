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

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.vfs.StandardFileSystems
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.impl.jar.CoreJarFileSystem
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.withLock

/**
 * The jar file system shares each jar's entry list across all environments in the class loader. Even a new environment can miss
 * classes added by a rebuild.
 */
internal object RebuiltJars {
    private val checking = ReentrantLock()
    private val building = ReentrantReadWriteLock()
    private val opened = mutableMapOf<String, Long>()
    private var reported = false

    /**
     * Do not call this from [build]. Clearing the shared jar cache waits for all active builds to finish, including the caller.
     */
    fun <T> fresh(classpath: Collection<String>, build: () -> T): T {
        checking.withLock {
            var rebuilt = false
            for (entry in classpath) {
                if (!entry.endsWith(".jar")) {
                    continue
                }
                val modified = File(entry).lastModified()
                val before = opened.put(entry, modified)
                rebuilt = rebuilt || (before != null && before != modified)
            }
            if (rebuilt) {
                building.writeLock().withLock(::drop)
            }
        }
        return building.readLock().withLock(build)
    }

    private fun drop() {
        try {
            if (ApplicationManager.getApplication() != null) {
                (VirtualFileManager.getInstance().getFileSystem(StandardFileSystems.JAR_PROTOCOL) as CoreJarFileSystem).clearHandlersCache()
            }
        } catch (failure: Throwable) {
            if (!reported) {
                reported = true
                System.err.println("entangler: a rebuilt jar keeps its old list of classes: $failure")
            }
        }
    }
}
