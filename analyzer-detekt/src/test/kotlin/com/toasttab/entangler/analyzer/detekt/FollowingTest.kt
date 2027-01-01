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

package com.toasttab.entangler.analyzer.detekt

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.nio.file.Path

private const val PRICES =
    "package shop\n\ndata class Price(val cents: Long, private var note: String) {\n" +
        "    fun doubled() = Price(cents * 2, note); fun half() = 1\n" +
        "    companion object { const val FREE = 0L }\n}\n\nfun <T : Any> List<T>.priced(): Int = size\n" +
        "val Map<String, List<Int>>.total: Int get() = 0\ntypealias Prices = List<Price>\nfun interface Pricing { fun price(): Price }\n"

class FollowingTest {
    @Test
    fun `finds names anywhere on a line, even after receivers and type parameters`() {
        val names = declaredAnywhere(PRICES)

        assertThat(names)
            .containsExactly("Price", "cents", "note", "doubled", "half", "FREE", "priced", "total", "Prices", "Pricing", "price")
    }

    @Test
    fun `ignores declarations in comments and strings, class references and unnamed objects`() {
        val text =
            "package shop\n\n// fun hidden() = 1\n/* class Gone */\nval shown = \"val quoted = 1\"\n" +
                "val kind = Price::class\nval listener = object : Runnable {\n    override fun run() = Unit\n}\n" +
                "fun pair() {\n    val (left, right) = 1 to 2\n    val summed = fun(x: Int) = x + left + right\n}\n"

        assertThat(declaredAnywhere(text)).containsExactly("shown", "kind", "listener", "run", "pair", "summed")
    }

    @Test
    fun `returns null for operators, backticked names or parenthesized receivers`() {
        val texts =
            listOf(
                "operator fun String.times(count: Int) = repeat(count)\n",
                "fun `two words`() = 1\n",
                "class `Odd Name`\n",
                "fun (() -> Unit).twice() = Unit\n",
                "val (() -> Unit).once: Int get() = 1\n",
                "class\nSplit\n",
                "val (first,\n    second) = pair\n",
                "fun <T\n> T.wide() = 1\n",
            )

        assertThat(texts.map(::declaredAnywhere).distinct()).containsExactly(null)
    }

    @Test
    fun `finds direct and indirect uses and skips unrelated files`() {
        val texts =
            mapOf(
                Path.of("Price.kt") to "class Price(val cents: Long)\n",
                Path.of("Cart.kt") to "class Cart {\n    fun total() = Price(1).cents\n}\n",
                Path.of("Receipt.kt") to "fun receipt(cart: Cart) = cart.total()\n",
                Path.of("Clock.kt") to "fun now() = 0L\n",
            )
        val changed = texts.filterKeys { it == Path.of("Price.kt") }

        val following = checkNotNull(following(changed, texts.keys.toList(), texts::get))

        assertThat(following.files).containsExactly(Path.of("Cart.kt"), Path.of("Receipt.kt")).inOrder()
        assertThat(following.texts.keys).containsExactly(Path.of("Price.kt"), Path.of("Cart.kt"), Path.of("Receipt.kt"))
    }

    @Test
    fun `returns null if a file is unreadable or a dependent file declares an operator`() {
        val changed = mapOf(Path.of("Price.kt") to "class Price(val cents: Long)\n")
        val sum = "operator fun Price.plus(other: Price) = Price(cents + other.cents)\n"

        val unreadable = following(changed, listOf(Path.of("Gone.kt"))) { null }
        val unnamed = following(changed, listOf(Path.of("Sum.kt"))) { sum }

        assertThat(listOf(unreadable, unnamed)).containsExactly(null, null)
    }
}
