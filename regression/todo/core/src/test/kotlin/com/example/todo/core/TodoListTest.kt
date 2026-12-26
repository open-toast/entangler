package com.example.todo.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TodoListTest {
    @Test
    fun `a task that is ticked off goes after the ones still to do`() {
        val list = TodoList()
        val milk = list.add("milk")!!
        list.add("bread")

        list.toggle(milk.id)

        assertEquals(listOf("bread", "milk"), list.all().map { it.title })
        assertEquals(1, list.remaining())
    }

    @Test
    fun `a title of nothing but spaces adds no task`() {
        assertNull(TodoList().add("   "))
    }

    @Test
    fun `clearing takes the done tasks off`() {
        val list = TodoList()
        list.toggle(list.add("milk")!!.id)
        list.add("bread")

        assertEquals(1, list.clearDone())
        assertEquals(listOf("bread"), list.all().map { it.title })
    }
}
