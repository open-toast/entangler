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

import com.example.todo.clock.Clock

/** What is due, by the day it is due on. */
class Agenda(
    private val clock: Clock
) {
    private val due = mutableMapOf<Long, MutableList<String>>()

    /** Has [title] fall due in [days] days. */
    fun plan(title: String, days: Long) {
        due.getOrPut(clock.today() + days) { mutableListOf() } += title
    }

    /** What is due today. */
    fun today(): List<String> =
        due[clock.today()].orEmpty()
}
