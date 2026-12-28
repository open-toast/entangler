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

package com.example.todo

import com.example.todo.core.Task
import java.time.LocalDate

/** Words a task and the list's heading for the screen. */
class TaskFormatter {
    /** The line the list shows for [task]. */
    fun line(task: Task): String = if (task.done) "[x] ${task.title}" else "[ ] ${task.title}"

    /** The heading over a list with [remaining] tasks still to do. */
    fun heading(remaining: Int): String =
        when {
            remaining == 0 -> "All done"
            remaining > 99 -> "99+ to do"
            else -> "$remaining to do, ${LocalDate.now()}"
        }
}
