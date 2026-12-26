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
