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

internal const val SCHEMA_CODEC = "org/gradle/internal/serialize/codecs/dm/ImmutableAttributesSchemaCodecKt"

internal const val RULE_TO_WRITE = "entanglerRuleToWrite"

private const val WRITE_CONTEXT = "org/gradle/internal/serialize/graph/WriteContext"
private const val RULE_TO_WRITE_DESCRIPTOR = "(L$WRITE_CONTEXT;Ljava/lang/Object;)Ljava/lang/Object;"
private const val PARAMETERS = "org/gradle/internal/buildtree/BuildModelParameters"
private const val RULES_PER_STRATEGY = 2

/**
 * Gradle's schema codec treats a wrapped `InstantiatingAction` as an opaque object. [RULE_TO_WRITE] must unwrap it so the codec
 * can restore the rule with the chain's own instantiator.
 */
internal class SchemaCodecRewrite(
    next: ClassVisitor
) : ClassVisitor(Opcodes.ASM9, next) {
    private var unwrapped = 0

    override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<String>?,): MethodVisitor {
        val method = super.visitMethod(access, name, descriptor, signature, exceptions)
        return if (name == "writeStrategy") RuleLoops(method) else method
    }

    override fun visitEnd() {
        check(unwrapped == RULES_PER_STRATEGY) { "writeStrategy takes rules from $unwrapped places, not $RULES_PER_STRATEGY" }
        val start = Label()
        val end = Label()
        val thrown = Label()
        val unchanged = Label()
        val method =
            super.visitMethod(
                Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC or Opcodes.ACC_SYNTHETIC,
                RULE_TO_WRITE,
                RULE_TO_WRITE_DESCRIPTOR,
                null,
                null
            )
        method.visitCode()
        method.visitTryCatchBlock(start, end, thrown, "java/lang/Throwable")
        method.visitLabel(start)
        method.visitVarInsn(Opcodes.ALOAD, 0)
        method.visitMethodInsn(
            Opcodes.INVOKEINTERFACE,
            WRITE_CONTEXT,
            "getIsolate",
            "()Lorg/gradle/internal/serialize/graph/WriteIsolate;",
            true
        )
        method.visitMethodInsn(
            Opcodes.INVOKEINTERFACE,
            "org/gradle/internal/serialize/graph/Isolate",
            "getOwner",
            "()Lorg/gradle/internal/serialize/graph/IsolateOwner;",
            true,
        )
        method.visitLdcInsn(Type.getObjectType(PARAMETERS))
        method.visitMethodInsn(
            Opcodes.INVOKEINTERFACE,
            "org/gradle/internal/serialize/graph/IsolateOwner",
            "service",
            "(Ljava/lang/Class;)Ljava/lang/Object;",
            true,
        )
        method.visitTypeInsn(Opcodes.CHECKCAST, PARAMETERS)
        method.visitMethodInsn(Opcodes.INVOKEINTERFACE, PARAMETERS, "isCachingModelBuilding", "()Z", true)
        method.visitJumpInsn(Opcodes.IFEQ, unchanged)
        method.visitVarInsn(Opcodes.ALOAD, 1)
        method.visitMethodInsn(Opcodes.INVOKESTATIC, COMPATIBILITY_CHAIN, UNWRAPPED, UNWRAPPED_DESCRIPTOR, false)
        method.visitMethodInsn(Opcodes.INVOKESTATIC, DISAMBIGUATION_CHAIN, UNWRAPPED, UNWRAPPED_DESCRIPTOR, false)
        method.visitInsn(Opcodes.ARETURN)
        method.visitLabel(end)
        method.visitLabel(thrown)
        method.visitFrame(Opcodes.F_SAME1, 0, null, 1, arrayOf("java/lang/Throwable"))
        method.visitInsn(Opcodes.POP)
        method.visitLabel(unchanged)
        method.visitFrame(Opcodes.F_SAME, 0, null, 0, null)
        method.visitVarInsn(Opcodes.ALOAD, 1)
        method.visitInsn(Opcodes.ARETURN)
        method.visitMaxs(0, 0)
        method.visitEnd()
        super.visitEnd()
    }

    private inner class RuleLoops(
        next: MethodVisitor
    ) : MethodVisitor(Opcodes.ASM9, next) {
        override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean,) {
            super.visitMethodInsn(opcode, owner, name, descriptor, isInterface)
            if (owner == "java/util/Iterator" && name == "next") {
                super.visitVarInsn(Opcodes.ALOAD, 0)
                super.visitInsn(Opcodes.SWAP)
                super.visitMethodInsn(Opcodes.INVOKESTATIC, SCHEMA_CODEC, RULE_TO_WRITE, RULE_TO_WRITE_DESCRIPTOR, false)
                unwrapped++
            }
        }
    }
}
