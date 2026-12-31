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

package com.toasttab.entangler.analyzer.api

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.lang.ref.SoftReference
import java.net.URLClassLoader

private class Kept(
    val array: Array<Any?>
)

private val kept = Kept(arrayOfNulls(2))
private val softly = mutableListOf<SoftReference<Any>>()

class HeldTest {
    @Test
    fun `reports the reference chain from a static field to a retained object`() {
        val watched = listOf(watchedKept(), Watched(URLClassLoader(emptyArray())))

        val held = held(watched)

        assertThat(held).hasSize(1)
        assertThat(held.single()).endsWith(
            "class ${HeldTest::class.java.name}Kt.kept -> ${Kept::class.java.name}.array -> [Ljava.lang.Object;[1] -> java.net.URLClassLoader"
        )
    }

    @Test
    fun `a soft reference alone does not retain an object`() {
        val loader = URLClassLoader(emptyArray())
        softly += SoftReference(loader)

        assertThat(held(listOf(Watched(loader)))).hasSize(1)
        assertThat(held(listOf(watchedSoftly()))).isEmpty()
    }

    @Test
    fun `threads that just exited do not retain their context class loader`() {
        val watched = List(ROUNDS) { ended() }

        assertThat(held(watched)).isEmpty()
    }

    private fun watchedKept(): Watched {
        val loader = URLClassLoader(emptyArray())
        kept.array[1] = loader
        return Watched(loader)
    }

    private fun watchedSoftly(): Watched {
        val loader = URLClassLoader(emptyArray())
        softly += SoftReference(loader)
        return Watched(loader)
    }

    private fun ended(): Watched {
        val loader = URLClassLoader(emptyArray())
        val threads = List(THREADS) { Thread { }.apply { contextClassLoader = loader } }
        threads.forEach(Thread::start)
        threads.forEach(Thread::join)
        return Watched(loader)
    }
}

private const val ROUNDS = 3
private const val THREADS = 4
