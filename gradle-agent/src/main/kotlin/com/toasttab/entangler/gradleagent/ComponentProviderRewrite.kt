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

internal const val COMPONENT_PROVIDER = "org/gradle/composite/internal/DefaultBuildTreeLocalComponentProvider"

internal const val RESOLVED = "entanglerResolved"

internal const val CACHING_COMPONENT_CACHE = "org.gradle.internal.cc.impl.ConfigurationCacheAwareLocalComponentCache"

private const val CACHE = "org/gradle/api/internal/artifacts/ivyservice/projectmodule/LocalComponentCache"
private const val STATE = "org/gradle/internal/component/local/model/LocalComponentGraphResolveState"
private const val RESOLVED_DESCRIPTOR = "(L$CACHE;L$STATE;)L$STATE;"
private const val LOCAL_ARTIFACT = "org/gradle/internal/component/local/model/LocalComponentArtifactMetadata"
private const val ITERATOR = "java/util/Iterator"

/**
 * Resolve artifact files in [RESOLVED] while `createLocalComponentState` still holds the project lock. With
 * [CACHING_COMPONENT_CACHE], Gradle otherwise looks them up on the consumer thread outside the lock and can create producer
 * tasks concurrently with the project thread.
 */
internal class ComponentProviderRewrite(
    next: ClassVisitor
) : ClassVisitor(Opcodes.ASM9, next) {
    private var returns = 0

    override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<String>?,): MethodVisitor {
        val method = super.visitMethod(access, name, descriptor, signature, exceptions)
        return if (name == "createLocalComponentState") Returns(method) else method
    }

    override fun visitEnd() {
        check(returns == 1) { "createLocalComponentState returns from $returns places, not 1" }
        val start = Label()
        val end = Label()
        val thrown = Label()
        val done = Label()
        val variants = Label()
        val sets = Label()
        val artifacts = Label()
        val arguments = arrayOf<Any>(CACHE, STATE)
        val method =
            super.visitMethod(
                Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC or Opcodes.ACC_SYNTHETIC,
                RESOLVED,
                RESOLVED_DESCRIPTOR,
                null,
                null
            )
        method.visitCode()
        method.visitTryCatchBlock(start, end, thrown, "java/lang/Throwable")
        method.visitLabel(start)
        method.visitLdcInsn(CACHING_COMPONENT_CACHE)
        method.visitVarInsn(Opcodes.ALOAD, 0)
        method.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Object", "getClass", "()Ljava/lang/Class;", false)
        method.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getName", "()Ljava/lang/String;", false)
        method.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "equals", "(Ljava/lang/Object;)Z", false)
        method.visitJumpInsn(Opcodes.IFEQ, done)
        method.visitVarInsn(Opcodes.ALOAD, 1)
        method.visitMethodInsn(
            Opcodes.INVOKEINTERFACE,
            STATE,
            "getCandidatesForGraphVariantSelection",
            "()L$STATE\$LocalComponentGraphSelectionCandidates;",
            true,
        )
        method.visitMethodInsn(
            Opcodes.INVOKEINTERFACE,
            "$STATE\$LocalComponentGraphSelectionCandidates",
            "getAllSelectableVariants",
            "()Ljava/util/List;",
            true,
        )
        method.iterateInto(VARIANTS)
        method.visitLabel(variants)
        method.visitFrame(Opcodes.F_FULL, VARIANTS + 1, arguments + ITERATOR, 0, emptyArray())
        method.nextOrJump(VARIANTS, done)
        method.visitTypeInsn(Opcodes.CHECKCAST, "org/gradle/internal/component/model/VariantGraphResolveState")
        method.visitMethodInsn(
            Opcodes.INVOKEINTERFACE,
            "org/gradle/internal/component/model/VariantGraphResolveState",
            "prepareForArtifactResolution",
            "()Lorg/gradle/internal/component/model/VariantArtifactResolveState;",
            true,
        )
        method.visitMethodInsn(
            Opcodes.INVOKEINTERFACE,
            "org/gradle/internal/component/model/VariantArtifactResolveState",
            "getArtifactVariants",
            "()Ljava/util/Set;",
            true,
        )
        method.iterateInto(SETS)
        method.visitLabel(sets)
        method.visitFrame(Opcodes.F_FULL, SETS + 1, arguments + ITERATOR + ITERATOR, 0, emptyArray())
        method.nextOrJump(SETS, variants)
        method.visitTypeInsn(Opcodes.CHECKCAST, "org/gradle/internal/component/model/VariantResolveMetadata")
        method.visitMethodInsn(
            Opcodes.INVOKEINTERFACE,
            "org/gradle/internal/component/model/VariantResolveMetadata",
            "getArtifacts",
            "()Lcom/google/common/collect/ImmutableList;",
            true,
        )
        method.iterateInto(ARTIFACTS)
        method.visitLabel(artifacts)
        method.visitFrame(Opcodes.F_FULL, ARTIFACTS + 1, arguments + ITERATOR + ITERATOR + ITERATOR, 0, emptyArray())
        method.nextOrJump(ARTIFACTS, sets)
        method.visitVarInsn(Opcodes.ASTORE, ARTIFACT)
        method.visitVarInsn(Opcodes.ALOAD, ARTIFACT)
        method.visitTypeInsn(Opcodes.INSTANCEOF, LOCAL_ARTIFACT)
        method.visitJumpInsn(Opcodes.IFEQ, artifacts)
        method.visitVarInsn(Opcodes.ALOAD, ARTIFACT)
        method.visitTypeInsn(Opcodes.CHECKCAST, LOCAL_ARTIFACT)
        method.visitMethodInsn(Opcodes.INVOKEINTERFACE, LOCAL_ARTIFACT, "getFile", "()Ljava/io/File;", true)
        method.visitInsn(Opcodes.POP)
        method.visitJumpInsn(Opcodes.GOTO, artifacts)
        method.visitLabel(end)
        method.visitLabel(thrown)
        method.visitFrame(Opcodes.F_FULL, arguments.size, arguments, 1, arrayOf("java/lang/Throwable"))
        method.visitInsn(Opcodes.POP)
        method.visitLabel(done)
        method.visitFrame(Opcodes.F_FULL, arguments.size, arguments, 0, emptyArray())
        method.visitVarInsn(Opcodes.ALOAD, 1)
        method.visitInsn(Opcodes.ARETURN)
        method.visitMaxs(0, 0)
        method.visitEnd()
        super.visitEnd()
    }

    private inner class Returns(
        next: MethodVisitor
    ) : MethodVisitor(Opcodes.ASM9, next) {
        override fun visitInsn(opcode: Int) {
            if (opcode == Opcodes.ARETURN) {
                super.visitVarInsn(Opcodes.ALOAD, 0)
                super.visitFieldInsn(Opcodes.GETFIELD, COMPONENT_PROVIDER, "localComponentCache", "L$CACHE;")
                super.visitInsn(Opcodes.SWAP)
                super.visitMethodInsn(Opcodes.INVOKESTATIC, COMPONENT_PROVIDER, RESOLVED, RESOLVED_DESCRIPTOR, false)
                returns++
            }
            super.visitInsn(opcode)
        }
    }
}

private const val VARIANTS = 2
private const val SETS = 3
private const val ARTIFACTS = 4
private const val ARTIFACT = 5

private fun MethodVisitor.iterateInto(local: Int) {
    visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/lang/Iterable", "iterator", "()L$ITERATOR;", true)
    visitVarInsn(Opcodes.ASTORE, local)
}

private fun MethodVisitor.nextOrJump(local: Int, exhausted: Label) {
    visitVarInsn(Opcodes.ALOAD, local)
    visitMethodInsn(Opcodes.INVOKEINTERFACE, ITERATOR, "hasNext", "()Z", true)
    visitJumpInsn(Opcodes.IFEQ, exhausted)
    visitVarInsn(Opcodes.ALOAD, local)
    visitMethodInsn(Opcodes.INVOKEINTERFACE, ITERATOR, "next", "()Ljava/lang/Object;", true)
}
