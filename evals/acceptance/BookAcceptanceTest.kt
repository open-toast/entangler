package com.example.todo.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BookAcceptanceTest {
    @Test
    fun books() {
        val book = TodoBook()
        val inbox = book.create(" Inbox ")!!
        assertNull(book.create("inbox"))
        assertNull(book.create("  "))
        book.create("Work")
        assertEquals(listOf("Inbox", "Work"), book.names())
        val milk = inbox.add("milk")!!
        inbox.add("bread")
        inbox.toggle(milk.id)
        assertTrue(book.move(milk.id, "Inbox", "Work"))
        assertEquals(listOf("bread"), inbox.all().map { it.title })
        val moved = book.list("Work")!!.all().single()
        assertEquals("milk", moved.title)
        assertTrue(moved.done)
        assertFalse(book.move(999, "Inbox", "Work"))
        assertFalse(book.move(1, "Inbox", "Nope"))
        assertEquals(1, book.remaining())
        assertTrue(book.remove("Work"))
        assertFalse(book.remove("Work"))
        assertEquals(listOf("Inbox"), book.names())
    }
}
