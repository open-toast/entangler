package com.toasttab.entangler.analyzer.shared

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.vfs.StandardFileSystems
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.impl.jar.CoreJarFileSystem
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The jar file system shares each jar's entry list across all environments in the class loader. Even a new environment can miss
 * classes added by a rebuild.
 */
internal object RebuiltJars {
    private val checking = ReentrantLock()
    private val opened = mutableMapOf<String, Long>()
    private var reported = false

    /**
     * Call before building an environment over [classpath] or it can pick up a rebuilt jar's old list of classes.
     */
    fun forget(classpath: Collection<String>) {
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
                try {
                    if (ApplicationManager.getApplication() != null) {
                        (
                            VirtualFileManager.getInstance().getFileSystem(
                                StandardFileSystems.JAR_PROTOCOL
                            ) as CoreJarFileSystem
                            ).clearHandlersCache()
                    }
                } catch (failure: Throwable) {
                    if (!reported) {
                        reported = true
                        System.err.println("entangler: a rebuilt jar keeps its old list of classes: $failure")
                    }
                }
            }
        }
    }
}
