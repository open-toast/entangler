package com.example.todo.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RenameAcceptanceTest {
    @Test
    fun renames() {
        val list = TodoList()
        val task = list.add("milk")!!
        assertTrue(list.rename(task.id, "  oat milk "))
        assertEquals("oat milk", list.all().single().title)
        assertFalse(list.rename(task.id, "   "))
        assertFalse(list.rename(task.id + 1, "x"))
        assertEquals("oat milk", list.all().single().title)
    }
}
