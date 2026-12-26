package com.example.todo.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SearchAcceptanceTest {
    @Test
    fun searches() {
        val list = TodoList()
        val milk = list.add("Buy oat milk")!!
        list.add("buy bread")
        list.add("Call Bob about milk run")
        list.toggle(milk.id)
        fun found(query: String) = list.search(query).map { it.title }
        assertEquals(listOf("Call Bob about milk run", "Buy oat milk"), found("milk"))
        assertEquals(listOf("Buy oat milk"), found("BUY -bread"))
        assertEquals(listOf("Buy oat milk"), found("\"oat milk\""))
        assertTrue(found("\"milk oat\"").isEmpty())
        assertEquals(listOf("Call Bob about milk run"), found("is:open milk"))
        assertEquals(listOf("Buy oat milk"), found("IS:DONE"))
        assertEquals(3, found("   ").size)
        assertEquals(listOf("Buy oat milk"), found("-\"milk run\" milk"))
        assertTrue(found("is:late").isEmpty())
        assertTrue(Search.matches(Task(1, "is:late fee"), "is:late"))
        assertFalse(Search.matches(Task(1, "fee"), "fee -fee"))
    }
}
