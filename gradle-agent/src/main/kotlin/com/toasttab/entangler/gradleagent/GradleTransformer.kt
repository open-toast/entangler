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

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import java.lang.instrument.ClassFileTransformer
import java.security.MessageDigest
import java.security.ProtectionDomain

internal class GradleTransformer(
    private val patches: Map<String, Patch>,
    private val record: Record
) : ClassFileTransformer {
    override fun transform(
        loader: ClassLoader?,
        className: String?,
        classBeingRedefined: Class<*>?,
        protectionDomain: ProtectionDomain?,
        classfileBuffer: ByteArray,
    ): ByteArray? {
        val patch = patches[className] ?: return null
        return try {
            val found = sha256(classfileBuffer)
            if (found == patch.sha256) {
                val rewritten = rewritten(patch, classfileBuffer)
                record.note("changed $className")
                rewritten
            } else {
                record.note("unchanged $className: its bytes are $found, not the known ${patch.sha256}")
                null
            }
        } catch (failure: Throwable) {
            record.note("unchanged $className: $failure")
            null
        }
    }
}

internal fun rewritten(patch: Patch, bytes: ByteArray): ByteArray {
    val reader = ClassReader(bytes)
    val writer = ClassWriter(reader, ClassWriter.COMPUTE_MAXS)
    reader.accept(patch.rewrite(writer), 0)
    return writer.toByteArray()
}

internal fun sha256(bytes: ByteArray): String =
    MessageDigest
        .getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it) }
