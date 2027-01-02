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

package com.toasttab.entangler.incremental

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText

class BlocksTest {
    @TempDir
    lateinit var temporary: Path

    private val blocks = Blocks { 7 }

    @Test
    fun `each half hour has one route that survives a restart with the same seed`() {
        val first = blocks.at(Instant.parse("2026-01-02T03:00:00Z"))
        val last = blocks.at(Instant.parse("2026-01-02T03:29:59Z"))
        val next = blocks.at(Instant.parse("2026-01-02T03:30:00Z"))
        val restarted = Blocks { 7 }.at(Instant.parse("2026-01-02T03:10:00Z"))

        assertThat(BLOCK).isEqualTo(Duration.ofMinutes(30))
        assertThat(first.index).isEqualTo(Instant.parse("2026-01-02T03:00:00Z").epochSecond / 1800)
        assertThat(last.index).isEqualTo(first.index)
        assertThat(next.index).isEqualTo(first.index + 1)
        assertThat(first.began).isEqualTo(Instant.parse("2026-01-02T03:00:00Z"))
        assertThat(last.began).isEqualTo(first.began)
        assertThat(last.ends).isEqualTo(next.began)
        assertThat(last.tooling).isEqualTo(first.tooling)
        assertThat(restarted.tooling).isEqualTo(first.tooling)
    }

    @Test
    fun `routes split roughly evenly without alternating and the sequence varies by seed`() {
        val start = Instant.parse("2026-01-02T00:00:00Z")
        val drawn = { from: Blocks -> (0L until 1000).map { from.at(start + BLOCK.multipliedBy(it)).tooling } }
        val one = drawn(blocks)
        val other = drawn(Blocks { 8 })
        val runs = one.zipWithNext().count { (before, after) -> before == after }

        assertThat(one.count { it }).isIn(430..570)
        assertThat(other).isNotEqualTo(one)
        assertThat(runs).isIn(400..600)
    }

    @Test
    fun `turn finds the first block with a different route`() {
        val start = blocks.at(Instant.parse("2026-01-02T00:00:00Z"))
        val turn = blocks.turn(start)
        val between = generateSequence(blocks.at(start.ends)) { blocks.at(it.ends) }.takeWhile { it.index < turn.index }.toList()

        assertThat(turn.tooling).isNotEqualTo(start.tooling)
        assertThat(turn.index).isGreaterThan(start.index)
        assertThat(between.all { it.tooling == start.tooling }).isTrue()
    }

    @Test
    fun `across seeds both routes are equally likely and repeat as often as they switch`() {
        val drawn =
            (0L until 400).map { seed ->
                (0L until 500).map { Blocks { seed * 7919 - 1500000 }.at(Instant.ofEpochSecond(it * 1800)).tooling }
            }
        val alike = drawn.sumOf { run -> run.zipWithNext().count { (before, after) -> before == after } }

        assertThat(drawn.sumOf { run -> run.count { it } }).isIn(99_000..101_000)
        assertThat(alike).isIn(98_800..100_800)
    }

    @Test
    fun `requests the seed only on the first draw`() {
        var asked = 0
        val lazy = Blocks { 7L.also { asked++ } }
        val before = asked

        lazy.at(Instant.EPOCH)
        lazy.at(Instant.EPOCH)

        assertThat(before).isEqualTo(0)
        assertThat(asked).isEqualTo(1)
    }

    @Test
    fun `persists the seed once and replaces it if unreadable`() {
        val file = temporary.resolve("seed").createDirectories().resolve("settings/route-seed")

        val made = seed(file) { 41 }
        val kept = seed(file) { 42 }
        file.writeText("not a number\n")
        val replaced = seed(file) { 43 }

        assertThat(made).isEqualTo(41)
        assertThat(kept).isEqualTo(41)
        assertThat(replaced).isEqualTo(43)
        assertThat(file.readText()).isEqualTo("43\n")
    }
}
