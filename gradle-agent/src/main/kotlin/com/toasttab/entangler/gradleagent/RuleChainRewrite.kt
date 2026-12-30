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
import org.objectweb.asm.Opcodes

internal const val COMPATIBILITY_CHAIN = "org/gradle/api/internal/attributes/DefaultCompatibilityRuleChain"
internal const val DISAMBIGUATION_CHAIN = "org/gradle/api/internal/attributes/DefaultDisambiguationRuleChain"

internal const val UNWRAPPED = "entanglerUnwrapped"

internal const val UNWRAPPED_DESCRIPTOR = "(Ljava/lang/Object;)Ljava/lang/Object;"

internal class RuleChainRewrite(
    next: ClassVisitor,
    private val chain: String
) : ClassVisitor(Opcodes.ASM9, next) {
    override fun visitEnd() {
        val wrapper = "$chain\$ValidatingAction"
        val other = Label()
        val method =
            super.visitMethod(
                Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_SYNTHETIC,
                UNWRAPPED,
                UNWRAPPED_DESCRIPTOR,
                null,
                null
            )
        method.visitCode()
        method.visitVarInsn(Opcodes.ALOAD, 0)
        method.visitTypeInsn(Opcodes.INSTANCEOF, wrapper)
        method.visitJumpInsn(Opcodes.IFEQ, other)
        method.visitVarInsn(Opcodes.ALOAD, 0)
        method.visitTypeInsn(Opcodes.CHECKCAST, wrapper)
        method.visitFieldInsn(Opcodes.GETFIELD, wrapper, "delegate", "Lorg/gradle/api/Action;")
        method.visitInsn(Opcodes.ARETURN)
        method.visitLabel(other)
        method.visitFrame(Opcodes.F_SAME, 0, null, 0, null)
        method.visitVarInsn(Opcodes.ALOAD, 0)
        method.visitInsn(Opcodes.ARETURN)
        method.visitMaxs(0, 0)
        method.visitEnd()
        super.visitEnd()
    }
}
