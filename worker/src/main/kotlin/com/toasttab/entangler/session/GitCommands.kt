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

internal fun commits(command: String): Boolean {
    val lexer = Lexer(command)
    val tokens = lexer.list()
    return lexer.whole && commits(tokens)
}

private fun commits(tokens: List<Token>): Boolean {
    val commands = mutableListOf(mutableListOf<Word>())
    for (token in tokens) {
        when (token) {
            is Operator -> commands += mutableListOf<Word>()
            is Word -> commands.last() += token
            is Redirect -> Unit
        }
    }
    return commands.any { words -> publishes(words.map { it.plain }) || words.any { word -> word.inner.any(::commits) } }
}

private fun publishes(words: List<String?>): Boolean {
    val run = words.dropWhile { it == null || it in BEFORE || ASSIGNMENT.matches(it) }
    if (run.firstOrNull()?.substringAfterLast('/') != GIT) {
        return false
    }
    var at = 1
    while (at < run.size && run[at]?.startsWith("-") == true) {
        at += if (run[at] in VALUED) 2 else 1
    }
    return run.getOrNull(at) in PUBLISHING
}

private const val GIT = "git"
private val PUBLISHING = setOf("commit", "push")
private val VALUED = setOf("-C", "-c", "--git-dir", "--work-tree", "--namespace", "--exec-path", "--super-prefix", "--config-env")
private val BEFORE = setOf("if", "then", "else", "elif", "while", "until", "do", "!", "{", "time", "nohup", "exec", "command", "env")
private val ASSIGNMENT = Regex("[A-Za-z_][A-Za-z0-9_]*=.*")
