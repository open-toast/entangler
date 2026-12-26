package com.example.todo.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

import java.time.LocalDate

class DueAcceptanceTest {
    @Test
    fun overdue() {
        val today = LocalDate.of(2026, 3, 10)
        val list = TodoList()
        list.add("none")
        list.add("late", today.minusDays(1))
        val later = list.add("later", today.minusDays(5))!!
        list.add("today", today)
        val done = list.add("done", today.minusDays(9))!!
        list.toggle(done.id)
        assertNull(Task(1, "x").due)
        assertEquals(today.minusDays(5), later.due)
        assertEquals(listOf("later", "late"), list.overdue(today).map { it.title })
        assertTrue(list.overdue(today.minusDays(30)).isEmpty())
        assertFalse(list.overdue(today).any { it.done })
    }
}
