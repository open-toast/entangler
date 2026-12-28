package com.toasttab.entangler.sync

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier

@Suppress("UNCHECKED_CAST")
internal fun <T> Any.read(name: String): T {
    val getter = "get${name.replaceFirstChar(Char::uppercaseChar)}"
    val method =
        javaClass.methods.firstOrNull {
            it.parameterCount == 0 && !Modifier.isStatic(it.modifiers) && (it.name == getter || it.name.startsWith("$getter$"))
        } ?: throw NoSuchMethodException("${javaClass.name} has no $getter")
    return call(method, this) as T
}

internal fun <T> Any.readOrNull(name: String): T? =
    try {
        read(name)
    } catch (_: NoSuchMethodException) {
        null
    }

internal fun Any.field(name: String): Any? {
    var type: Class<*>? = javaClass
    while (type != null) {
        val found = type.declaredFields.firstOrNull { it.name == name }
        if (found != null) {
            found.isAccessible = true
            return found.get(this)
        }
        type = type.superclass
    }
    return null
}

internal fun implements(type: Class<*>?, name: String): Boolean =
    type != null && (type.name == name || implements(type.superclass, name) || type.interfaces.any { implements(it, name) })

internal fun call(method: Method, owner: Any?, vararg arguments: Any?): Any? {
    method.isAccessible = true
    try {
        return method.invoke(owner, *arguments)
    } catch (failure: InvocationTargetException) {
        throw failure.cause ?: failure
    }
}
