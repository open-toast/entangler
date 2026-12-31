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

package com.toasttab.entangler.gradleagent

import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type

internal const val ACTION_EXECUTOR = "org/gradle/launcher/exec/DefaultBuildTreeActionExecutor"

internal const val STABLE = "entanglerStable"
private const val STABLE_DESCRIPTOR = "(Ljava/lang/Object;)Ljava/lang/Object;"
private const val HASHED = "payloadHashProvider"
private const val HASHED_DESCRIPTOR = "(Ljava/lang/Object;)Ljava/util/function/Supplier;"

/**
 * [STABLE] must load [StableKey] through the system class loader because only that loader can see the agent.
 */
internal class ActionExecutorRewrite(
    next: ClassVisitor
) : ClassVisitor(Opcodes.ASM9, next) {
    private var hashed = 0

    override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<String>?,): MethodVisitor {
        val method = super.visitMethod(access, name, descriptor, signature, exceptions)
        return if (name == HASHED && descriptor == HASHED_DESCRIPTOR) Stabilized(method) else method
    }

    override fun visitEnd() {
        check(hashed == 1) { "$HASHED is declared $hashed times, not once" }
        val start = Label()
        val end = Label()
        val thrown = Label()
        val method = super.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_SYNTHETIC, STABLE, STABLE_DESCRIPTOR, null, null)
        method.visitCode()
        method.visitTryCatchBlock(start, end, thrown, "java/lang/Throwable")
        method.visitLabel(start)
        method.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/ClassLoader", "getSystemClassLoader", "()Ljava/lang/ClassLoader;", false)
        method.visitLdcInsn(StableKey::class.java.name)
        method.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/ClassLoader", "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;", false)
        method.visitLdcInsn("of")
        method.visitInsn(Opcodes.ICONST_1)
        method.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Class")
        method.visitInsn(Opcodes.DUP)
        method.visitInsn(Opcodes.ICONST_0)
        method.visitLdcInsn(Type.getObjectType("java/lang/Object"))
        method.visitInsn(Opcodes.AASTORE)
        method.visitMethodInsn(
            Opcodes.INVOKEVIRTUAL,
            "java/lang/Class",
            "getMethod",
            "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;",
            false,
        )
        method.visitInsn(Opcodes.ACONST_NULL)
        method.visitInsn(Opcodes.ICONST_1)
        method.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object")
        method.visitInsn(Opcodes.DUP)
        method.visitInsn(Opcodes.ICONST_0)
        method.visitVarInsn(Opcodes.ALOAD, 0)
        method.visitInsn(Opcodes.AASTORE)
        method.visitMethodInsn(
            Opcodes.INVOKEVIRTUAL,
            "java/lang/reflect/Method",
            "invoke",
            "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;",
            false,
        )
        method.visitInsn(Opcodes.ARETURN)
        method.visitLabel(end)
        method.visitLabel(thrown)
        method.visitFrame(Opcodes.F_SAME1, 0, null, 1, arrayOf("java/lang/Throwable"))
        method.visitInsn(Opcodes.POP)
        method.visitVarInsn(Opcodes.ALOAD, 0)
        method.visitInsn(Opcodes.ARETURN)
        method.visitMaxs(0, 0)
        method.visitEnd()
        super.visitEnd()
    }

    private inner class Stabilized(
        next: MethodVisitor
    ) : MethodVisitor(Opcodes.ASM9, next) {
        override fun visitCode() {
            super.visitCode()
            hashed++
            visitVarInsn(Opcodes.ALOAD, 1)
            visitMethodInsn(Opcodes.INVOKESTATIC, ACTION_EXECUTOR, STABLE, STABLE_DESCRIPTOR, false)
            visitVarInsn(Opcodes.ASTORE, 1)
        }
    }
}
