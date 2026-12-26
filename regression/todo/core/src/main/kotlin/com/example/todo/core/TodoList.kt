package com.example.todo.core

/** The tasks of one list, in the order they were added. */
class TodoList {
    private val tasks = mutableListOf<Task>()
    private var next = 1

    /** Adds a task that says [title], and returns it. A title of nothing but spaces adds none. */
    fun add(title: String): Task? {
        val trimmed = title.trim()
        if (trimmed.isEmpty()) {
            return null
        }
        return Task(next++, trimmed).also { tasks += it }
    }

    /** Ticks the task [id] off, or back on. Returns whether there is such a task. */
    fun toggle(id: Int): Boolean {
        val index = tasks.indexOfFirst { it.id == id }
        if (index < 0) {
            return false
        }
        tasks[index] = tasks[index].copy(done = !tasks[index].done)
        return true
    }

    /** Takes the tasks that are done off the list, and returns how many there were. */
    fun clearDone(): Int {
        val before = tasks.size
        tasks.removeAll { it.done }
        return before - tasks.size
    }

    /** The tasks still to do, then the ones that are done. */
    fun all(): List<Task> = tasks.sortedBy { it.done }

    /** How many tasks are still to do. */
    fun remaining(): Int = tasks.count { !it.done }
}
