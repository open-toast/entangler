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

package com.toasttab.entangler.harness

/** The behavior the worker tracks for a tool call. */
sealed interface ToolCall {
    /** A shell invocation of [command] in the session directory unless the call specifies a different [directory]. */
    data class Shell(
        val command: String?,
        val directory: String? = null
    ) : ToolCall

    /** A request to read the file at [path]. */
    data class Read(
        val path: String
    ) : ToolCall

    /** A request to write [content] to the file at [path]. */
    data class Write(
        val path: String,
        val content: String
    ) : ToolCall

    /** A request to apply [replacements] in order to the file at [path]. */
    data class Edit(
        val path: String,
        val replacements: List<Replacement>
    ) : ToolCall

    /** A change to the files at [paths] whose details are unknown until the tool runs. */
    data class Change(
        val paths: List<String>
    ) : ToolCall

    /** A tool call that neither reads nor writes any file the worker tracks. */
    data object Other : ToolCall
}

/** A substitution of [new] for the first occurrence of [old] in a file, or for every occurrence if [all] is set. */
data class Replacement(
    val old: String,
    val new: String,
    val all: Boolean = false
) {
    /** Returns [text] with the replacement applied, or null if it does not contain [old]. */
    fun apply(text: String): String? =
        when {
            old !in text -> null
            all -> text.replace(old, new)
            else -> text.replaceFirst(old, new)
        }
}
