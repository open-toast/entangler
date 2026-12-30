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

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File

private const val LOCAL_ARTIFACT = "org.gradle.internal.component.local.model.LocalComponentArtifactMetadata"
private const val STATE = "org.gradle.internal.component.local.model.LocalComponentGraphResolveState"

private fun cachingCache(): Any =
    patched
        .type(CACHING_COMPONENT_CACHE)
        .constructors
        .single()
        .newInstance(patched.fake("org.gradle.internal.cc.impl.BuildTreeConfigurationCache") { _, _ -> null })

private fun otherCache(): Any =
    patched.fake("org.gradle.api.internal.artifacts.ivyservice.projectmodule.LocalComponentCache") { _, _ -> null }

private fun state(files: List<String>, asked: (String) -> File): Any {
    val variants =
        files.map { file ->
            val local = patched.fake(LOCAL_ARTIFACT) { name, _ -> if (name == "getFile") asked(file) else error(name) }
            val foreign = patched.fake("org.gradle.internal.component.model.ComponentArtifactMetadata") { name, _ -> error(name) }
            val artifacts = patched.type("com.google.common.collect.ImmutableList").static("copyOf", listOf(foreign, local))
            val set = patched.fake("org.gradle.internal.component.model.VariantResolveMetadata") { _, _ -> artifacts }
            val resolution = patched.fake("org.gradle.internal.component.model.VariantArtifactResolveState") { _, _ -> setOf(set) }
            patched.fake("org.gradle.internal.component.local.model.LocalVariantGraphResolveState") { _, _ -> resolution }
        }
    val candidates = patched.fake("$STATE\$LocalComponentGraphSelectionCandidates") { _, _ -> variants }
    return patched.fake(STATE) { _, _ -> candidates }
}

private fun resolved(cache: Any, state: Any): Any? =
    patched.type(COMPONENT_PROVIDER).static(RESOLVED, cache, state)

class ComponentProviderRewriteTest {
    @Test
    fun `resolves every local artifact file when Gradle caches models per project`() {
        val asked = mutableListOf<String>()
        val state =
            state(listOf("a.jar", "b.jar")) {
                asked += it
                File(it)
            }

        assertThat(resolved(cachingCache(), state)).isSameInstanceAs(state)
        assertThat(asked).containsExactly("a.jar", "b.jar").inOrder()
    }

    @Test
    fun `resolves nothing without per-project model caching`() {
        val state = state(listOf("a.jar")) { error("asked for $it") }

        assertThat(resolved(otherCache(), state)).isSameInstanceAs(state)
    }

    @Test
    fun `leaves unresolved artifact files for the store to handle`() {
        val asked = mutableListOf<String>()
        val state =
            state(listOf("a.jar", "b.jar")) {
                asked += it
                error("cannot create the task")
            }

        assertThat(resolved(cachingCache(), state)).isSameInstanceAs(state)
        assertThat(asked).containsExactly("a.jar")
    }

    @Test
    fun `resolves project state once as Gradle returns it under the project lock`() {
        val calls = mutableMapOf<String, Int>()
        val transformer = GradleTransformer(knownGradle.getValue(gradleVersion), Record(null, 0))
        val reader = ClassReader(transformer.transform(null, COMPONENT_PROVIDER, null, null, stock.shipped(COMPONENT_PROVIDER)))
        reader.accept(
            object : ClassVisitor(Opcodes.ASM9) {
                override fun visitMethod(
                    access: Int,
                    method: String,
                    descriptor: String,
                    signature: String?,
                    exceptions: Array<String>?,
                ): MethodVisitor =
                    object : MethodVisitor(Opcodes.ASM9) {
                        override fun visitMethodInsn(opcode: Int, owner: String, name: String, called: String, isInterface: Boolean,) {
                            if (name == RESOLVED) {
                                calls.merge(method, 1, Int::plus)
                            }
                        }
                    }
            },
            0,
        )

        assertThat(calls).containsExactly("createLocalComponentState", 1)
    }
}
