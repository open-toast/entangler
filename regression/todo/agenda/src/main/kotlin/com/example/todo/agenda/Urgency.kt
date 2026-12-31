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

package com.example.todo.agenda

/** How soon something is due, in words. */
fun urgency(days: Long): String =
    when {
        days < 0 ->
            "overdue"
        days == 0L -> "today"
        else -> "later"
    }

/** What an agenda with nothing due says. */
const val NOTHING_DUE =
    "Nothing is due today, nothing is due tomorrow and nothing is due on any of the days after that, so the agenda has nothing at all to show here"
