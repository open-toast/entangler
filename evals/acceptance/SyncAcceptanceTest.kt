package com.example.todo.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncAcceptanceTest {
    @Test
    fun mergesBothWays() {
        val phone = Replica("phone")
        val tablet = Replica("tablet")
        val milk = phone.add("  milk ")!!
        assertEquals("phone-1", milk)
        assertNull(phone.add(" "))
        tablet.sync(phone)
        assertEquals(listOf(Entry("phone-1", "milk", false)), tablet.tasks())
        phone.rename(milk, "oat milk")
        tablet.rename(milk, "soy milk")
        tablet.toggle(milk)
        val bread = tablet.add("bread")!!
        assertEquals("tablet-1", bread)
        phone.add("eggs")
        phone.sync(tablet)
        assertEquals(phone.tasks(), tablet.tasks())
        assertEquals(listOf("soy milk", "eggs", "bread"), phone.tasks().map { it.title })
        assertTrue(phone.tasks().first().done)
        assertTrue(phone.changesSince(tablet.seen()).isEmpty())
        phone.remove(bread)
        tablet.rename(bread, "rye bread")
        tablet.toggle(bread)
        tablet.sync(phone)
        assertEquals(phone.tasks(), tablet.tasks())
        assertEquals(listOf("soy milk", "eggs"), tablet.tasks().map { it.title })
        assertFalse(tablet.rename(bread, "x"))
        assertFalse(phone.toggle("nope-9"))
        assertFalse(phone.rename(milk, "  "))
    }

    @Test
    fun mergeOrderDoesNotMatter() {
        val a = Replica("a")
        val b = Replica("b")
        val c = Replica("c")
        val one = a.add("one")!!
        b.merge(a.changesSince(emptyMap()))
        b.toggle(one)
        a.toggle(one)
        a.rename(one, "uno")
        b.add("two")
        val fromA = a.changesSince(emptyMap())
        val fromB = b.changesSince(emptyMap())
        c.merge(fromB.reversed())
        c.merge(fromA)
        c.merge(fromA)
        a.merge(fromB)
        b.merge(fromA)
        assertEquals(a.tasks(), b.tasks())
        assertEquals(a.tasks(), c.tasks())
        assertEquals(listOf("uno", "two"), a.tasks().map { it.title })
        assertEquals(a.seen(), c.seen())
    }
}
