package com.example.todo.core

import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QuickAddAcceptanceTest {
    private val today = LocalDate.of(2026, 1, 28)

    @Test
    fun parses() {
        val draft = QuickAdd.parse("  Buy   Oat milk !HIGH #Home tomorrow #shop-2 every week !urgent # ", today)!!
        assertEquals("Buy Oat milk !urgent #", draft.title)
        assertEquals(Priority.HIGH, draft.priority)
        assertEquals(today.plusDays(1), draft.due)
        assertEquals(Repeat.WEEKLY, draft.repeat)
        assertEquals(setOf("home", "shop-2"), draft.tags)
        assertNull(QuickAdd.parse("!low #x today", today))
        assertEquals(LocalDate.of(2026, 2, 4), QuickAdd.parse("a wed", today)!!.due)
        assertEquals(LocalDate.of(2026, 1, 29), QuickAdd.parse("a Thursday", today)!!.due)
        assertEquals("a 2026-02-30", QuickAdd.parse("a 2026-02-30", today)!!.title)
        assertEquals(LocalDate.of(2026, 3, 1), QuickAdd.parse("a today 2026-03-01", today)!!.due)
        assertEquals(today, QuickAdd.parse("a every day", today)!!.due)
        assertEquals(Priority.LOW, QuickAdd.parse("a !high !low", today)!!.priority)
        assertEquals("pay every bill", QuickAdd.parse("pay every bill", today)!!.title)
    }

    @Test
    fun repeatsAndOrders() {
        val list = TodoList()
        val rent = list.add(QuickAdd.parse("rent 2026-01-31 every month #Home", today)!!)
        list.add(QuickAdd.parse("later 2026-03-01", today)!!)
        list.add(QuickAdd.parse("urgent !high", today)!!)
        list.add(QuickAdd.parse("sooner 2026-01-29", today)!!)
        list.add(QuickAdd.parse("someday", today)!!)
        assertEquals(listOf("urgent", "sooner", "rent", "later", "someday"), list.all().map { it.title })
        assertTrue(list.toggle(rent.id))
        val next = list.all().first { it.title == "rent" && !it.done }
        assertEquals(LocalDate.of(2026, 2, 28), next.due)
        assertEquals(Repeat.MONTHLY, next.repeat)
        assertEquals(setOf("home"), next.tags)
        assertEquals(2, list.tagged("HOME").size)
        list.toggle(rent.id)
        assertEquals(2, list.all().count { it.title == "rent" })
        assertFalse(list.all().first { it.id == rent.id }.done)
    }
}
