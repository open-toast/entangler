package com.example.todo.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FilterAcceptanceTest {
    @Test
    fun filters() {
        val list = TodoList()
        val a = list.add("a")!!
        list.add("b")
        list.toggle(a.id)
        assertEquals(listOf("b", "a"), list.all().map { it.title })
        assertEquals(listOf("b", "a"), list.all(Filter.ALL).map { it.title })
        assertEquals(listOf("b"), list.all(Filter.ACTIVE).map { it.title })
        assertEquals(listOf("a"), list.all(Filter.DONE).map { it.title })
        assertTrue(list.all(Filter.DONE).single().done)
        assertFalse(list.all(Filter.ACTIVE).single().done)
        assertNull(list.add(""))
    }
}
