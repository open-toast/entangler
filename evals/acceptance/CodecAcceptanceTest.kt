package com.example.todo.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CodecAcceptanceTest {
    @Test
    fun roundTrips() {
        val tasks = listOf(Task(1, "plain"), Task(4, "a,b \"q\" \\ back", true), Task(9, "two\nlines\tand tab"), Task(12, " "))
        assertEquals(tasks, TodoCodec.decode(TodoCodec.encode(tasks)))
        assertTrue(TodoCodec.decode("").isEmpty())
        assertTrue(TodoCodec.decode(TodoCodec.encode(emptyList())).isEmpty())
        val list = TodoList()
        list.restore(tasks)
        assertEquals(4, list.all().size)
        assertEquals(13, list.add("next")!!.id)
        assertFalse(list.all().first().done)
        assertNull(list.add(""))
    }
}
