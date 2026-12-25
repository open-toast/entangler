package com.toasttab.entangler.sync

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

private open class Base {
    private val hidden = "from the base"
}

private class Held : Base() {
    private val own = "from the class"
    internal val mangled = "internal"
    val plain = "public"

    fun getFailing(): String =
        error("cannot be read")

    companion object {
        @JvmStatic
        fun getShared(): String =
            "static"
    }
}

class ReflectionTest {
    private val held = Held()

    @Test
    fun `reads properties through getters with or without a module suffix`() {
        assertThat(held.read<String>("plain")).isEqualTo("public")
        assertThat(held.read<String>("mangled")).isEqualTo("internal")
    }

    @Test
    fun `names the missing getter when a property is absent`() {
        val failure = assertThrows<NoSuchMethodException> { held.read<String>("absent") }

        assertThat(failure).hasMessageThat().contains("getAbsent")
        assertThat(held.readOrNull<String>("absent")).isNull()
        assertThat(held.readOrNull<String>("plain")).isEqualTo("public")
    }

    @Test
    fun `ignores static methods when looking up instance properties`() {
        assertThat(held.readOrNull<String>("shared")).isNull()
    }

    @Test
    fun `propagates the getter's original exception`() {
        val failure = assertThrows<IllegalStateException> { held.read<String>("failing") }

        assertThat(failure).hasMessageThat().isEqualTo("cannot be read")
    }

    @Test
    fun `reads a field from its declaring class`() {
        assertThat(held.field("own")).isEqualTo("from the class")
        assertThat(held.field("hidden")).isEqualTo("from the base")
        assertThat(held.field("absent")).isNull()
    }
}
