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

package com.android.tools.lint

import com.android.tools.lint.model.LintModelVariant
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.lang.invoke.MethodHandles
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A wrapper that passes the project's build variant through [asking] each time lint requests it.
 *
 * The build's lint task supplies the variant from the module's lint model, including the compile dependencies and the
 * module's own coordinates. A project loaded from a descriptor has no variant. Supplying one directly makes lint's client
 * treat the build directories as its own.
 *
 * The project class can't be subclassed, so the wrapper modifies the getter in lint's class before defining it. Install the
 * wrapper before anything in the class loader uses that class. The wrapper must be in the same package because the lookup
 * can only define classes in its own package.
 */
object AnsweredVariant {
    private val installed = AtomicBoolean()

    /** Whether the project passes its build variant through [asking]. False until [install] successfully defines the project class. */
    @Volatile
    var telling = false
        private set

    /** A callback on the thread running lint that takes lint's build variant and returns the variant the project should report. */
    val asking = ThreadLocal<((LintModelVariant?) -> LintModelVariant?)?>()

    /** Returns the thread's callback result for lint's build variant [stock], or [stock] if the callback is absent or returns null. */
    @JvmStatic
    fun answer(stock: LintModelVariant?): LintModelVariant? =
        asking.get()?.invoke(stock) ?: stock

    /** Defines the wrapped project class once per class loader and reports lint versions it can't wrap. */
    fun install() {
        if (!installed.compareAndSet(false, true)) {
            return
        }
        try {
            val stock = checkNotNull(javaClass.classLoader.getResourceAsStream("$PROJECT.class")) { "no $PROJECT.class" }
            MethodHandles.lookup().defineClass(checkNotNull(answering(stock.use { it.readBytes() })) { "$PROJECT has another getter" })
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
        var wrapped = false
        val wrapping =
            object : ClassVisitor(Opcodes.ASM9, writer) {
                override fun visitMethod(
                    access: Int,
                    name: String,
                    descriptor: String,
                    signature: String?,
                    exceptions: Array<String>?,
                ): MethodVisitor? {
                    if (name != GETTER || descriptor != VARIANT) {
                        return super.visitMethod(access, name, descriptor, signature, exceptions)
                    }
                    wrapped = true
                    val method = super.visitMethod(access, name, descriptor, signature, exceptions)
                    method.visitCode()
                    method.visitVarInsn(Opcodes.ALOAD, 0)
                    method.visitMethodInsn(Opcodes.INVOKESPECIAL, reader.className, name + STOCK, descriptor, false)
                    method.visitMethodInsn(Opcodes.INVOKESTATIC, ANSWERED, "answer", ANSWER, false)
                    method.visitInsn(Opcodes.ARETURN)
                    method.visitMaxs(1, 1)
                    method.visitEnd()
                    return super.visitMethod(Opcodes.ACC_PRIVATE or Opcodes.ACC_SYNTHETIC, name + STOCK, descriptor, signature, exceptions)
                }
            }
        reader.accept(wrapping, 0)
        return writer.toByteArray().takeIf { wrapped }
    }

    private fun report(failure: Throwable) {
        System.err.println("entangler: lint's projects cannot tell which checks ask for the build's lint model: $failure")
    }
}

private const val PROJECT = "com/android/tools/lint/ManualProject"
private const val ANSWERED = "com/android/tools/lint/AnsweredVariant"
private const val GETTER = "getBuildVariant"
private const val VARIANT = "()Lcom/android/tools/lint/model/LintModelVariant;"
private const val ANSWER = "(Lcom/android/tools/lint/model/LintModelVariant;)Lcom/android/tools/lint/model/LintModelVariant;"
private const val STOCK = "\$stock"
