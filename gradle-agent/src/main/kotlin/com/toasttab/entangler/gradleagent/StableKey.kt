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

import java.security.MessageDigest

/**
 * Stable configuration cache keys for Tooling API build actions that opt in.
 *
 * Gradle normally hashes the serialized action together with a class loader ID that changes each time the client starts.
 * Clients can include [TOKEN] in the action to reuse cached results across restarts.
 */
object StableKey {
    /**
     * Returns the input Gradle hashes for its cache key. If the serialized action in [payload] contains [TOKEN], the input
     * is [TOKEN] followed by the SHA-256 digest of the serialized action, excluding the client's class loader metadata.
     * Returns the original payload if the token is absent or the payload can't be read.
     */
    @JvmStatic
    fun of(payload: Any?): Any? =
        try {
            val chunks = payload?.takeIf { it.javaClass.name == PAYLOAD }?.let { it.javaClass.getMethod(SERIALIZED).invoke(it) as List<*> }
            val bytes = chunks.orEmpty().filterIsInstance<ByteArray>()
            val whole = bytes.size == chunks.orEmpty().size
            if (whole && bytes.any { TOKEN in String(it, Charsets.ISO_8859_1) }) "$TOKEN ${digest(bytes)}" else payload
        } catch (_: Throwable) {
            payload
        }

    private fun digest(chunks: List<ByteArray>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        chunks.forEach {
            digest.update(it.size.toString().toByteArray())
            digest.update(it)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

/** Marker a client includes as a separate string in its build action to key Gradle's cache by the serialized action alone. */
const val TOKEN = "entangler.stable-key"
private const val PAYLOAD = "org.gradle.tooling.internal.provider.serialization.SerializedPayload"
private const val SERIALIZED = "getSerializedModel"
