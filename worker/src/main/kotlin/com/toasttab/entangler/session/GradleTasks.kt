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

import java.nio.file.Path

internal class Script(
    val directory: Path,
    val text: String
)

internal class GradleAsked(
    val paths: List<String>,
    val scripts: List<Script>
) {
    val tasks = paths.map { it.substringAfterLast(':') }
}

internal fun gradleAsked(command: String, directory: Path?, read: (Path) -> String?): GradleAsked {
    val shell = Followed(read)
    shell.run(command, Scope(mutableMapOf(), directory), nested = false)
    return if (shell.certain) GradleAsked(shell.paths, shell.scripts) else GradleAsked(emptyList(), emptyList())
}

internal fun gradleTasks(command: String): List<String> =
    gradleAsked(command, null) { null }.tasks

internal fun gradleTaskPaths(command: String): List<String> =
    gradleAsked(command, null) { null }.paths

private class Scope(
    val variables: MutableMap<String, String?>,
    var directory: Path?
) {
    fun copy(): Scope =
        Scope(variables.toMutableMap(), directory)
}

private sealed interface Step

private class Paren(
    val opens: Boolean
) : Step

private class Simple(
    val words: List<Word>,
    val redirects: List<Pair<Redirect, Word?>>,
    val before: String,
    val after: String
) : Step {
    val leading = words.takeWhile { it.plain in KEYWORDS }.mapNotNull { it.plain }

    val said = words.drop(leading.size)
}

private class Loop(
    val name: String,
    val values: List<String>,
    val end: Int
)

private class Assignment(
    val name: String,
    val adds: Boolean,
    val value: List<Piece>
)

private class Followed(
    private val read: (Path) -> String?
) {
    val paths = mutableListOf<String>()
    val scripts = mutableListOf<Script>()

    var certain = true
        private set

    private val written = mutableMapOf<Path, String?>()

    private var blind = false
    private var ran = 0
    private var followed = 0

    fun run(text: String, scope: Scope, nested: Boolean) {
        val lexer = Lexer(text)
        val tokens = lexer.list()
        certain = certain && lexer.whole
        run(steps(tokens), scope, nested, maybe = false)
    }

    private fun steps(tokens: List<Token>): List<Step> {
        val steps = mutableListOf<Step>()
        val words = mutableListOf<Word>()
        val redirects = mutableListOf<Pair<Redirect, Word?>>()
        var before = ""
        var naming: Redirect? = null
        for (token in tokens) {
            when (token) {
                is Word ->
                    if (naming == null) {
                        words += token
                    } else {
                        redirects += naming to token
                        naming = null
                    }

                is Redirect ->
                    if (token.heredoc == null) {
                        naming = token
                    } else {
                        redirects += token to null
                    }

                is Operator -> {
                    if (words.isNotEmpty() || redirects.isNotEmpty()) {
                        steps += Simple(words.toList(), redirects.toList(), before, token.text)
                        words.clear()
                        redirects.clear()
                    }
                    before = token.text
                    naming = null
                    if (token.text == "(" || token.text == ")") {
                        steps += Paren(token.text == "(")
                    }
                }
            }
        }
        if (words.isNotEmpty() || redirects.isNotEmpty()) {
            steps += Simple(words, redirects, before, "")
        }
        return steps
    }

    private fun run(steps: List<Step>, scope: Scope, nested: Boolean, maybe: Boolean) {
        val scopes = ArrayDeque(listOf(scope))
        var blocks = 0
        var index = 0
        while (index < steps.size && certain) {
            val step = steps[index++]
            val within = scopes.last()
            when (step) {
                is Paren ->
                    if (step.opens) {
                        scopes.addLast(within.copy())
                    } else if (scopes.size > 1) {
                        scopes.removeLast()
                    }

                is Simple -> {
                    certain = ++ran <= MAX_STEPS
                    val unsure = maybe || blocks > 0
                    blocks = (blocks + step.leading.count { it in OPENING } - step.leading.count { it in CLOSING }).coerceAtLeast(0)
                    val loops = step.said.firstOrNull()?.plain == "for"
                    val loop = if (loops && !unsure) loop(step, steps, index, within) else null
                    if (loop != null) {
                        for (value in loop.values) {
                            within.variables[loop.name] = value
                            run(steps.subList(index, loop.end), within, nested, maybe = false)
                        }
                        index = loop.end + 1
                    } else if (loops) {
                        step.said.getOrNull(1)?.plain?.let { within.variables[it] = null }
                        blocks++
                    } else {
                        execute(step, within, nested, unsure || step.before == "||")
                    }
                }
            }
        }
    }

    private fun loop(step: Simple, steps: List<Step>, from: Int, scope: Scope): Loop? {
        val name = step.said.getOrNull(1)?.plain?.takeIf { NAME.matches(it) && step.said.getOrNull(2)?.plain == "in" } ?: return null
        val values = step.said.drop(3).flatMap { fields(it, scope) }
        val end = done(steps, from) ?: return null
        return Loop(name, values.filterNotNull(), end).takeIf { values.size == it.values.size && values.size <= MAX_VALUES }
    }

    private fun done(steps: List<Step>, from: Int): Int? {
        var loops = 0
        for (index in from until steps.size) {
            val step = steps[index] as? Simple ?: continue
            for (word in step.leading + listOfNotNull(step.said.firstOrNull()?.plain)) {
                if (word in LOOPS) {
                    loops++
                } else if (word == "done" && loops-- == 0) {
                    return index
                }
            }
        }
        return null
    }

    private fun execute(step: Simple, scope: Scope, nested: Boolean, maybe: Boolean) {
        step.said.flatMap { it.inner }.forEach { run(steps(it), scope.copy(), nested, maybe) }
        val unsure = maybe || step.before == "|" || step.after == "|" || step.after == "&" || step.after == "("
        val set = step.said.takeWhile { assignment(it) != null }
        val declares = step.said.firstOrNull()?.plain in DECLARING
        if (declares || set.size == step.said.size) {
            step.said.mapNotNull(::assignment).forEach { assign(it, scope, unsure) }
            return
        }
        val command = unwrapped(step.said.drop(set.size).flatMap { fields(it, scope) })
        wrote(step, command, scope, unsure)
        val first = command.firstOrNull() ?: return
        val named = command.drop(1)
        when {
            first == "cd" -> {
                val into = named.firstOrNull()?.takeIf { !maybe && !UNRESOLVED.containsMatchIn(it) }
                scope.directory = into?.let { scope.directory?.resolve(it)?.normalize() }
            }

            first == "pushd" || first == "popd" -> scope.directory = null

            first == "unset" || first == "read" -> named.filterNotNull().forEach { scope.variables[it] = null }

            GRADLE.matches(first) -> paths += tasks(named).takeIf { !nested || !maybe }.orEmpty()

            nested -> Unit

            first.substringAfterLast('/') in SHELLS -> interpreted(step, named, scope)

            '/' in first -> {
                val text = text(first, scope)
                if (text != null && (SCRIPT.containsMatchIn(first) || SHELL_LINE.containsMatchIn(text.lineSequence().first()))) {
                    script(text, scope)
                }
            }
        }
    }

    private fun assignment(word: Word): Assignment? {
        val first = word.pieces.firstOrNull() as? Text ?: return null
        val match = ASSIGNED.matchEntire(first.text)?.takeIf { !first.quoted } ?: return null
        return Assignment(
            match.groupValues[1],
            match.groupValues[2] == "+",
            listOf(Text(match.groupValues[3], quoted = false)) + word.pieces.drop(1)
        )
    }

    private fun assign(assignment: Assignment, scope: Scope, unsure: Boolean) {
        val said = if (unsure) null else assignment.value.map { piece(it, scope) }.takeIf { null !in it }?.joinToString("")
        val had = if (assignment.adds) scope.variables[assignment.name] else ""
        scope.variables[assignment.name] = if (said == null || had == null) null else had + said
    }

    private fun piece(piece: Piece, scope: Scope): String? =
        when (piece) {
            is Text -> piece.text
            is Variable -> scope.variables[piece.name]
            Unknown -> null
        }

    private fun fields(word: Word, scope: Scope): List<String?> {
        val fields = mutableListOf<String?>()
        val current = StringBuilder()
        var sure = true
        var open = false

        fun close() {
            fields += current.toString().takeIf { sure }
            current.clear()
            sure = true
            open = false
        }
        for (piece in word.pieces) {
            val said = piece(piece, scope)
            if (said == null || piece !is Variable || piece.quoted) {
                current.append(said.orEmpty())
                sure = sure && said != null
                open = true
                continue
            }
            said.split(SPACE).forEachIndexed { index, part ->
                if (index > 0 && open) {
                    close()
                }
                if (part.isNotEmpty()) {
                    current.append(part)
                    open = true
                }
            }
        }
        if (open) {
            close()
        }
        return fields
    }

    private fun unwrapped(words: List<String?>): List<String?> =
        when (words.firstOrNull()) {
            in WRAPPERS -> unwrapped(words.drop(1))
            "caffeinate" -> unwrapped(words.drop(1).dropWhile { it?.startsWith("-") == true })
            "timeout" -> unwrapped(words.drop(2))
            else -> words
        }

    private fun tasks(words: List<String?>): List<String> {
        if (words.any { it in ELSEWHERE }) {
            return emptyList()
        }
        return words.mapIndexedNotNull { index, word ->
            word?.takeIf { !it.startsWith("-") && words.getOrNull(index - 1) !in OPTIONS_WITH_A_VALUE && TASK.matches(it) }
        }
    }

    private fun wrote(step: Simple, command: List<String?>, scope: Scope, unsure: Boolean) {
        val outputs = step.redirects.filter { it.first.output }
        val redirected = outputs.map { (_, word) -> word?.let { fields(it, scope).singleOrNull() } }
        val copied = if (command.firstOrNull() == "tee") command.drop(1).filter { it?.startsWith("-") != true } else emptyList()
        val known = !unsure && command == listOf("cat") && outputs.size == 1 && !outputs.single().first.append
        for (target in redirected + copied) {
            val file = target?.let { scope.directory?.resolve(it)?.normalize() }
            if (file == null) {
                blind = true
            } else {
                written[file] = heredoc(step).takeIf { known }
            }
        }
    }

    private fun heredoc(step: Simple): String? =
        step.redirects.firstNotNullOfOrNull { it.first.heredoc }?.takeIf { it.literal || EXPANDED.none(it.text::contains) }?.text

    private fun interpreted(step: Simple, named: List<String?>, scope: Scope) {
        var index = 0
        while (named.getOrNull(index)?.let { it.startsWith("-") || it.startsWith("+") } == true) {
            val option = named[index].orEmpty()
            if (!option.startsWith("--") && 'c' in option) {
                return
            }
            index += if (option in VALUED || (!option.startsWith("--") && option.last() in "oO")) 2 else 1
        }
        val text = if (index < named.size) named[index]?.let { text(it, scope) } else heredoc(step)
        text?.let { script(it, scope) }
    }

    private fun text(path: String, scope: Scope): String? {
        val file = scope.directory?.resolve(path)?.normalize() ?: return null
        return if (file in written || blind) written[file] else read(file)
    }

    private fun script(text: String, scope: Scope) {
        val directory = scope.directory
        if (directory != null && followed++ < MAX_SCRIPTS) {
            val before = paths.size
            run(text, Scope(mutableMapOf(), directory), nested = true)
            if (paths.size > before) {
                scripts += Script(directory, text)
            }
        }
    }
}

private val KEYWORDS: Set<String?> =
    setOf("if", "then", "elif", "else", "fi", "do", "done", "while", "until", "case", "esac", "select", "{", "}", "!")
private val OPENING = setOf("if", "while", "until", "case", "select")
private val CLOSING = setOf("fi", "done", "esac")
private val LOOPS = setOf("for", "while", "until", "select")
private val DECLARING: Set<String?> = setOf("export", "local", "readonly", "declare", "typeset")
private val WRAPPERS: Set<String?> = setOf("time", "nohup", "exec", "command")
private val SHELLS = setOf("sh", "bash", "zsh", "dash", "ksh")

private val VALUED = setOf("--rcfile", "--init-file")
private val NAME = Regex("""[A-Za-z_]\w*""")
private val ASSIGNED = Regex("""([A-Za-z_]\w*)(\+?)=(.*)""", RegexOption.DOT_MATCHES_ALL)
private val GRADLE = Regex("""(?:\S*/)?gradlew?""")
private val SPACE = Regex("""\s+""")
private val TASK = Regex("""[:A-Za-z][:\w.-]*""")

private val SCRIPT = Regex("""\.(?:sh|bash|zsh)$""")

private val SHELL_LINE = Regex("""^#!.*[/ ](?:sh|bash|zsh|dash|ksh)\b""")

private val UNRESOLVED = Regex("""^-|[*?\[{~]""")

private val EXPANDED = listOf("$", "`", "\\")
private val OPTIONS_WITH_A_VALUE: Set<String?> =
    """
    -x --exclude-task --tests -I --init-script -g --gradle-user-home --max-workers --priority --console --warning-mode
    --project-cache-dir --include-build --configuration --dependency --task
    """.split(SPACE).filter(String::isNotEmpty).toSet()

private val ELSEWHERE: Set<String?> = setOf("-p", "--project-dir", "-b", "--build-file", "-c", "--settings-file")
private const val MAX_STEPS = 5_000
private const val MAX_VALUES = 64
private const val MAX_SCRIPTS = 8
