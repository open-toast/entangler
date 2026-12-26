package com.example.todo.core

/**
 * One thing to do.
 *
 * @property id what the list knows the task by
 * @property title what the task says
 * @property done whether it has been ticked off
 */
data class Task(
    val id: Int,
    val title: String,
    val done: Boolean = false,
)
