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

package com.example.todo.core

/**
 * One thing to do.
 *
 * @property id the task's identifier in the list
 * @property title the task's text
 * @property done whether it has been ticked off
 */
data class Task(
    val id: Int,
    val title: String,
    val done: Boolean = false,
) {
    /** The title as it was typed, for a list that shows it unchanged. */
    fun rawTitle(): String = title
}
