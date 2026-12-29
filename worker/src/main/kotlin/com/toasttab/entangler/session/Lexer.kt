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

package com.toasttab.entangler.session

internal sealed interface Piece

internal class Text(
    val text: String,
    val quoted: Boolean
) : Piece

internal class Variable(
    val name: String,
    val quoted: Boolean
) : Piece

internal data object Unknown : Piece

internal sealed interface Token

internal class Word(
    val pieces: List<Piece>,
    val inner: List<List<Token>>
) : Token {
    val plain = (pieces.singleOrNull() as? Text)?.takeIf { !it.quoted }?.text
}

internal class Operator(
    val text: String
) : Token

internal class Redirect(
    val output: Boolean,
    val append: Boolean,
    var heredoc: Heredoc? = null
) : Token

internal class Heredoc(
    val text: String,
    val literal: Boolean
)

internal class Lexer(
    private val text: String
) {
    private class Pending(
        val redirect: Redirect,
        val end: String,
        val indented: Boolean,
        val literal: Boolean
    )

    private var at = 0
    private val pending = mutableListOf<Pending>()

    var whole = true
        private set

    fun list(substituted: Boolean = false): List<Token> {
        val tokens = mutableListOf<Token>()
        var depth = 0
        while (at < text.length) {
            val char = text[at]
            when {
                char == '\n' -> {
                    at++
                    tokens += Operator("\n")
                    bodies()
                }

                char == ' ' || char == '\t' || char == '\r' -> at++

                char == '\\' && text.startsWith("\\\n", at) -> at += 2

                char == '#' -> at = text.indexOf('\n', at).takeIf { it >= 0 } ?: text.length

                char == ';' -> {
                    at += if (text.startsWith(";;", at)) 2 else 1
                    tokens += Operator(";")
                }

                char == '&' && text.startsWith("&>", at) -> {
                    at++
                    tokens += redirect()
                }

                char == '&' || char == '|' -> tokens += operator(char)

                char == '(' -> {
                    at++
                    depth++
                    tokens += Operator("(")
                }

                char == ')' -> {
                    at++
                    if (substituted && depth == 0) {
                        return tokens
                    }
                    depth--
                    tokens += Operator(")")
                }

                char == '<' || char == '>' -> tokens += redirect()

                char.isDigit() && REDIRECTED.matchesAt(text, at) -> {
                    at = text.indexOfAny(charArrayOf('<', '>'), at)
                    tokens += redirect()
                }

                else -> tokens += word()
            }
        }
        whole = whole && !substituted && pending.isEmpty()
        return tokens
    }

    private fun operator(char: Char): Operator {
        val doubled = text.getOrNull(at + 1) == char
        val both = char == '|' && text.getOrNull(at + 1) == '&'
        at += if (doubled || both) 2 else 1
        return Operator(if (doubled) "$char$char" else "$char")
    }

    private fun redirect(): List<Token> {
        if (text.startsWith("<<", at) && !text.startsWith("<<<", at)) {
            return listOf(heredoc())
        }
        if (text.startsWith("<(", at) || text.startsWith(">(", at)) {
            at += 2
            return listOf(Word(listOf(Unknown), listOf(list(substituted = true))))
        }
        val output = text[at] == '>'
        val from = at
        while (at < text.length && text[at] in "<>|&") {
            at++
        }
        val operator = text.substring(from, at)
        val copied = COPIED.matchAt(text, at)?.takeIf { operator.endsWith("&") }
        if (copied != null) {
            at = copied.range.last + 1
            return emptyList()
        }
        return listOf(Redirect(output, operator.startsWith(">>")))
    }

    private fun heredoc(): Redirect {
        at += 2
        val indented = text.getOrNull(at) == '-'
        if (indented) {
            at++
        }
        while (text.getOrNull(at) == ' ' || text.getOrNull(at) == '\t') {
            at++
        }
        val from = at
        while (at < text.length && text[at] !in " \t\n;&|()<>") {
            at++
        }
        val named = text.substring(from, at)
        val redirect = Redirect(output = false, append = false)
        pending += Pending(redirect, named.filter { it !in "'\"\\" }, indented, named.any { it in "'\"\\" })
        return redirect
    }

    private fun bodies() {
        for (document in pending) {
            val lines = mutableListOf<String>()
            var ended = false
            while (!ended && at < text.length) {
                val end = text.indexOf('\n', at).takeIf { it >= 0 } ?: text.length
                val line = text.substring(at, end)
                at = minOf(end + 1, text.length)
                ended = (if (document.indented) line.trimStart('\t') else line).trimEnd('\r') == document.end
                if (!ended) {
                    lines += line
                }
            }
            whole = whole && ended
            document.redirect.heredoc = Heredoc(lines.joinToString("") { "$it\n" }, document.literal)
        }
        pending.clear()
    }

    private fun word(): Word {
        val pieces = mutableListOf<Piece>()
        val inner = mutableListOf<List<Token>>()
        val plain = StringBuilder()

        fun flush() {
            if (plain.isNotEmpty()) {
                pieces += Text(plain.toString(), quoted = false)
                plain.clear()
            }
        }
        while (at < text.length && text[at] !in " \t\r\n;&|()<>") {
            val char = text[at]
            when (char) {
                '\'' -> {
                    flush()
                    val end = text.indexOf('\'', at + 1)
                    whole = whole && end >= 0
                    pieces += Text(text.substring(at + 1, if (end >= 0) end else text.length), quoted = true)
                    at = if (end >= 0) end + 1 else text.length
                }

                '"' -> {
                    flush()
                    at++
                    quoted(pieces, inner)
                }

                '\\' -> {
                    flush()
                    val escaped = text.substring(minOf(at + 1, text.length), minOf(at + 2, text.length))
                    if (escaped != "\n") {
                        pieces += Text(escaped, quoted = true)
                    }
                    at = minOf(at + 2, text.length)
                }

                '$', '`' -> {
                    flush()
                    pieces += expansion(quoted = false, inner)
                }

                else -> {
                    plain.append(char)
                    at++
                }
            }
        }
        flush()
        return Word(pieces, inner)
    }

    private fun quoted(pieces: MutableList<Piece>, inner: MutableList<List<Token>>) {
        val literal = StringBuilder()
        while (at < text.length && text[at] != '"') {
            val char = text[at]
            if (char == '\\' && at + 1 < text.length && text[at + 1] in ESCAPED) {
                literal.append(text[at + 1])
                at += 2
            } else if (char == '$' || char == '`') {
                pieces += Text(literal.toString(), quoted = true)
                literal.clear()
                pieces += expansion(quoted = true, inner)
            } else {
                literal.append(char)
                at++
            }
        }
        whole = whole && at < text.length
        at++
        pieces += Text(literal.toString(), quoted = true)
    }

    private fun expansion(quoted: Boolean, inner: MutableList<List<Token>>): Piece {
        if (text[at] == '`') {
            val end = text.indexOf('`', at + 1)
            whole = whole && end >= 0
            val within = Lexer(text.substring(at + 1, if (end >= 0) end else text.length))
            inner += within.list()
            whole = whole && within.whole
            at = if (end >= 0) end + 1 else text.length
            return Unknown
        }
        at++
        val name = NAME.matchAt(text, at)
        return when {
            name != null -> {
                at = name.range.last + 1
                Variable(name.value, quoted)
            }

            text.startsWith("(", at) -> {
                at++
                inner += list(substituted = true)
                Unknown
            }

            text.startsWith("{", at) -> {
                val end = text.indexOf('}', at)
                whole = whole && end >= 0
                val within = text.substring(at + 1, if (end >= 0) end else text.length)
                at = if (end >= 0) end + 1 else text.length
                if (NAME.matches(within)) Variable(within, quoted) else Unknown
            }

            at < text.length && text[at] in PARAMETERS -> {
                at++
                Unknown
            }

            else -> Text("\$", quoted)
        }
    }
}

private val NAME = Regex("""[A-Za-z_]\w*""")

private val REDIRECTED = Regex("""\d+[<>]""")

private val COPIED = Regex("""(?:\d+|-)(?=[\s;&|()<>]|$)""")

private const val ESCAPED = "\$`\"\\\n"

private const val PARAMETERS = "0123456789@*#?\$!-"
