package com.toasttab.entangler.bridge.protocol

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.lang.reflect.GenericArrayType
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.TypeVariable
import java.lang.reflect.WildcardType

private val PROTOCOL = DetektProtocol::class.java.packageName
private val PROTOCOLS = listOf(DetektProtocol::class.java, LintProtocol::class.java, SpotlessProtocol::class.java)

private fun classes(type: Type): List<Class<*>> =
    when (type) {
        is Class<*> -> listOf(generateSequence(type) { it.componentType }.last())
        is ParameterizedType -> classes(type.rawType) + type.actualTypeArguments.flatMap(::classes)
        is GenericArrayType -> classes(type.genericComponentType)
        is WildcardType -> (type.upperBounds + type.lowerBounds).flatMap(::classes)
        is TypeVariable<*> -> type.bounds.flatMap(::classes)
        else -> emptyList()
    }

private fun named(type: Class<*>): List<Class<*>> =
    (
        type.declaredConstructors.filterNot { it.isSynthetic }.flatMap { it.genericParameterTypes.toList() } +
            type.declaredMethods.filterNot { it.isSynthetic }.flatMap { it.genericParameterTypes.toList() + it.genericReturnType } +
            type.declaredFields.map { it.genericType } +
            type.genericInterfaces + listOfNotNull(type.genericSuperclass)
        ).flatMap(::classes) + type.declaredClasses + type.permittedSubclasses.orEmpty()

private fun reachable(): Set<Class<*>> {
    val reached = linkedSetOf<Class<*>>()
    val ahead = ArrayDeque(PROTOCOLS)
    while (ahead.isNotEmpty()) {
        val type = ahead.removeFirst()
        if (reached.add(type) && type.packageName == PROTOCOL) {
            ahead += named(type)
        }
    }
    return reached
}

class ProtocolTest {
    @Test
    fun `bridge signatures use only JDK and protocol types shared with the worker`() {
        val foreign = reachable().filterNot { it.isPrimitive || it.name.startsWith("java.") || it.packageName == PROTOCOL }

        assertThat(foreign).isEmpty()
    }

    @Test
    fun `includes types referenced only in lists, nested types or alternative replies to a call`() {
        val inside = listOf(DetektSource::class.java, CompileError::class.java, SpotlessRequest.Step::class.java, SpotlessUnreadable::class.java)

        assertThat(reachable()).containsAtLeastElementsIn(inside)
    }
}
