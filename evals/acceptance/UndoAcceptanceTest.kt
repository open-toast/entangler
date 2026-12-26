package com.example.todo.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UndoAcceptanceTest {
    @Test
    fun undoesAndRedoes() {
        val list = TodoList()
        assertFalse(list.canUndo())
        assertFalse(list.undo())
        val a = list.add("a")!!
        val b = list.add("b")!!
        assertNull(list.add(" "))
        list.toggle(a.id)
        val before = list.all()
        assertEquals(1, list.clearDone())
        assertTrue(list.undo())
        assertEquals(before, list.all())
        assertTrue(list.canRedo())
        assertTrue(list.redo())
        assertEquals(listOf(b), list.all())
        assertFalse(list.redo())
        assertTrue(list.undo())
        assertTrue(list.undo())
        assertEquals(listOf(a, b), list.all())
        assertTrue(list.undo())
        assertEquals(listOf(a), list.all())
        val c = list.add("c")!!
        assertFalse(list.canRedo())
        assertTrue(c.id != b.id)
        assertFalse(list.toggle(999))
        assertTrue(list.undo())
        assertTrue(list.undo())
        assertFalse(list.undo())
        assertTrue(list.all().isEmpty())
    }

    @Test
    fun keepsFiftySteps() {
        val list = TodoList()
        repeat(60) { list.add("t$it") }
        var undone = 0
        while (list.undo()) undone++
        assertEquals(50, undone)
        assertEquals(10, list.all().size)
    }
}
