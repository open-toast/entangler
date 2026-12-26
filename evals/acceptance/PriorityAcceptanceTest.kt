package com.example.todo.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PriorityAcceptanceTest {
    @Test
    fun orders() {
        val list = TodoList()
        list.add("a")
        list.add("b", Priority.HIGH)
        list.add("c", Priority.LOW)
        list.add("d", Priority.HIGH)
        assertEquals(Priority.NORMAL, Task(1, "x").priority)
        assertEquals(listOf("b", "d", "a", "c"), list.all().map { it.title })
        list.toggle(list.all().first().id)
        assertEquals(listOf("d", "a", "c", "b"), list.all().map { it.title })
        assertTrue(list.all().last().done)
        assertFalse(list.all().first().done)
        assertNull(list.add(" ", Priority.HIGH))
    }
}
