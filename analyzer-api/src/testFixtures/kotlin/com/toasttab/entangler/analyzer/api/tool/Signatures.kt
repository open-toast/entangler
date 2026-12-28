package com.toasttab.entangler.analyzer.api.tool

import java.lang.reflect.GenericArrayType
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.TypeVariable
import java.lang.reflect.WildcardType

val CONTRACT: String = ToolHalf::class.java.packageName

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

fun reachable(roots: List<Class<*>>, shared: Set<String>): Set<Class<*>> {
    val reached = linkedSetOf<Class<*>>()
    val ahead = ArrayDeque(roots)
    while (ahead.isNotEmpty()) {
        val type = ahead.removeFirst()
        if (reached.add(type) && type.packageName in shared) {
            ahead += named(type)
        }
    }
    return reached
}

fun foreign(reached: Set<Class<*>>, shared: Set<String>): List<Class<*>> =
    reached.filterNot { it.isPrimitive || it.name.startsWith("java.") || it.packageName in shared }
