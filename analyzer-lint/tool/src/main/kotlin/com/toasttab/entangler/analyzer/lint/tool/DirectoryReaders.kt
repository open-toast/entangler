package com.toasttab.entangler.analyzer.lint.tool

import com.android.tools.lint.detector.api.Issue
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.util.concurrent.ConcurrentHashMap

internal object DirectoryReaders {
    private val known = ConcurrentHashMap<Class<*>, Boolean>()

    fun among(issues: Collection<Issue>): List<Issue> =
        issues.filter { issue -> known.computeIfAbsent(issue.implementation.detectorClass, ::lists) }

    private fun lists(detector: Class<*>): Boolean {
        val calls = Calls()
        val loader = detector.classLoader ?: return false
        val pending = ArrayDeque(listOf(detector.name.replace('.', '/')))
        val read = mutableSetOf<String>()
        while (pending.isNotEmpty() && !(calls.asksForDirectory && calls.listsDirectory)) {
            val name = pending.removeFirst()
            if (!read.add(name)) {
                continue
            }
            val bytes = loader.getResourceAsStream("$name.class")?.use { it.readBytes() } ?: continue
            ClassReader(bytes).accept(Reading(calls, name, pending), ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
        }
        return calls.asksForDirectory && calls.listsDirectory
    }

    private class Calls {
        var asksForDirectory = false
        var listsDirectory = false
    }

    private class Reading(
        private val calls: Calls,
        private val outer: String,
        private val nested: ArrayDeque<String>
    ) : ClassVisitor(Opcodes.ASM9) {
        override fun visitInnerClass(name: String, outerName: String?, innerName: String?, access: Int) {
            if (name.startsWith("$outer$")) {
                nested += name
            }
        }

        override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<String>?): MethodVisitor =
            object : MethodVisitor(Opcodes.ASM9) {
                override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean) {
                    if (owner == PROJECT && name in DIRECTORIES) {
                        calls.asksForDirectory = true
                    }
                    if (LISTING[owner]?.contains(name) == true) {
                        calls.listsDirectory = true
                    }
                }
            }
    }
}

private const val PROJECT = "com/android/tools/lint/detector/api/Project"
private val DIRECTORIES =
    setOf(
        "getDir",
        "getReferenceDir",
        "getJavaSourceFolders",
        "getTestSourceFolders",
        "getUnitTestSourceFolders",
        "getInstrumentationTestSourceFolders",
        "getTestFixturesSourceFolders",
        "getGeneratedSourceFolders",
    )
private val LISTING =
    mapOf(
        "java/io/File" to setOf("list", "listFiles"),
        "kotlin/io/FilesKt" to setOf("walk", "walk\$default", "walkTopDown", "walkBottomUp"),
        "kotlin/io/FilesKt__FileTreeWalkKt" to setOf("walk", "walk\$default", "walkTopDown", "walkBottomUp"),
        "java/nio/file/Files" to setOf("walk", "list", "find", "newDirectoryStream", "walkFileTree"),
        "kotlin/io/path/PathsKt" to
            setOf(
                "listDirectoryEntries",
                "listDirectoryEntries\$default",
                "walk",
                "useDirectoryEntries",
                "forEachDirectoryEntry",
                "visitFileTree"
            ),
    )
