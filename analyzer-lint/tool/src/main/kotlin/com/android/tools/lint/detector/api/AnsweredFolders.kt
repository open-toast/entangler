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

package com.android.tools.lint.detector.api

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.lang.invoke.MethodHandles
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A wrapper for lint's [Project] getters that lets clients supply unit test, instrumented test and test fixture directories
 * through [UNIT_TEST_FOLDERS], [INSTRUMENTATION_TEST_FOLDERS] and [TEST_FIXTURES_FOLDERS], respectively. Each getter falls
 * back to lint's result if its property is unset. Lint returns empty lists unless the project comes from a Gradle lint model.
 * Projects loaded from descriptors can't be subclassed and have no way to set these directories.
 *
 * Each request for the project directory or any source folder also notifies [asking] so the run can detect when a check
 * accesses the module's files.
 *
 * Install the wrapper before anything in the class loader uses [Project]. It defines a modified copy of lint's class with the
 * getters wrapped and must be in the same package as [Project] to define it.
 */
object AnsweredFolders {
    private val installed = AtomicBoolean()

    /** Whether [Project] invokes [asking] on directory requests. Defaults to false until [install] successfully defines the modified class. */
    @Volatile
    var telling = false
        private set

    /** The callback for the current lint thread. [Project] invokes it when asked for a module directory. */
    val asking = ThreadLocal<Runnable?>()

    /** Runs the current thread's callback, if set, when [Project] is asked for its directory or source folders. */
    @JvmStatic
    fun asked() {
        asking.get()?.run()
    }

    /** Defines [Project] once per class loader. If the lint version is unsupported, reports it and leaves lint's getters unchanged. */
    fun install() {
        if (!installed.compareAndSet(false, true)) {
            return
        }
        try {
            val stock = checkNotNull(javaClass.classLoader.getResourceAsStream("$PROJECT.class")) { "no $PROJECT.class" }
            MethodHandles.lookup().defineClass(checkNotNull(answering(stock.use { it.readBytes() })) { "$PROJECT has other getters" })
            telling = true
        } catch (failure: LinkageError) {
            report(failure)
        } catch (failure: Exception) {
            report(failure)
        }
    }

    internal fun answering(stock: ByteArray): ByteArray? {
        val reader = ClassReader(stock)
        val writer = ClassWriter(reader, 0)
        var wrapped = 0
        val wrapping =
            object : ClassVisitor(Opcodes.ASM9, writer) {
                override fun visitMethod(
                    access: Int,
                    name: String,
                    descriptor: String,
                    signature: String?,
                    exceptions: Array<String>?,
                ): MethodVisitor? {
                    val expected = if (name in KEYS) GETTER else TOLD[name]
                    if (descriptor != expected || access and Opcodes.ACC_STATIC != 0) {
                        return super.visitMethod(access, name, descriptor, signature, exceptions)
                    }
                    wrapped++
                    answer(super.visitMethod(access, name, descriptor, signature, exceptions), reader.className, name, descriptor, KEYS[name])
                    return super.visitMethod(Opcodes.ACC_PRIVATE or Opcodes.ACC_SYNTHETIC, name + STOCK, descriptor, signature, exceptions)
                }
            }
        reader.accept(wrapping, 0)
        return writer.toByteArray().takeIf { wrapped == KEYS.size + TOLD.size }
    }

    private fun answer(method: MethodVisitor, owner: String, name: String, descriptor: String, key: String?) {
        method.visitCode()
        method.visitMethodInsn(Opcodes.INVOKESTATIC, ANSWERED, "asked", "()V", false)
        if (key != null) {
            val stock = Label()
            method.visitVarInsn(Opcodes.ALOAD, 0)
            method.visitLdcInsn(key)
            method.visitMethodInsn(Opcodes.INVOKEVIRTUAL, owner, "getClientProperty", "(Ljava/lang/Object;)Ljava/lang/Object;", false)
            method.visitVarInsn(Opcodes.ASTORE, 1)
            method.visitVarInsn(Opcodes.ALOAD, 1)
            method.visitTypeInsn(Opcodes.INSTANCEOF, LIST)
            method.visitJumpInsn(Opcodes.IFEQ, stock)
            method.visitVarInsn(Opcodes.ALOAD, 1)
            method.visitTypeInsn(Opcodes.CHECKCAST, LIST)
            method.visitInsn(Opcodes.ARETURN)
            method.visitLabel(stock)
            method.visitFrame(Opcodes.F_APPEND, 1, arrayOf("java/lang/Object"), 0, null)
        }
        method.visitVarInsn(Opcodes.ALOAD, 0)
        method.visitMethodInsn(Opcodes.INVOKESPECIAL, owner, name + STOCK, descriptor, false)
        method.visitInsn(Opcodes.ARETURN)
        method.visitMaxs(2, 2)
        method.visitEnd()
    }

    private fun report(failure: Throwable) {
        System.err.println("entangler: lint's projects name no test or test-fixture source folders, nor tell which checks list files: $failure")
    }
}

/** Client property key for the list of files that [Project] returns from `getUnitTestSourceFolders`. */
const val UNIT_TEST_FOLDERS = "entangler.unitTestSourceFolders"

/** Client property key for the list of files that [Project] returns from `getInstrumentationTestSourceFolders`. */
const val INSTRUMENTATION_TEST_FOLDERS = "entangler.instrumentationTestSourceFolders"

/** Client property key for the list of files that [Project] returns from `getTestFixturesSourceFolders`. */
const val TEST_FIXTURES_FOLDERS = "entangler.testFixturesSourceFolders"

private const val PROJECT = "com/android/tools/lint/detector/api/Project"
private const val ANSWERED = "com/android/tools/lint/detector/api/AnsweredFolders"
private const val LIST = "java/util/List"
private const val DIRECTORY = "()Ljava/io/File;"
private const val GETTER = "()Ljava/util/List;"
private const val STOCK = "\$stock"
private val KEYS =
    mapOf(
        "getUnitTestSourceFolders" to UNIT_TEST_FOLDERS,
        "getInstrumentationTestSourceFolders" to INSTRUMENTATION_TEST_FOLDERS,
        "getTestFixturesSourceFolders" to TEST_FIXTURES_FOLDERS,
    )
private val TOLD =
    mapOf(
        "getDir" to DIRECTORY,
        "getReferenceDir" to DIRECTORY,
        "getJavaSourceFolders" to GETTER,
        "getTestSourceFolders" to GETTER,
        "getGeneratedSourceFolders" to GETTER,
    )
