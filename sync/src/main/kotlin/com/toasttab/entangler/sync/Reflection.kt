/*
 * Copyright (c) 2026 Toast, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.toasttab.entangler.sync

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * Reads property [name] through its getter. Task and extension properties are looked up by name because this code cannot
 * access the build plugins' class loaders. For Kotlin `internal` properties, the getter name ends with a dollar sign
 * followed by the module name.
 */
@Suppress("UNCHECKED_CAST")
fun <T> Any.read(name: String): T {
    val getter = "get${name.replaceFirstChar(Char::uppercaseChar)}"
    val method =
        javaClass.methods.firstOrNull {
            it.parameterCount == 0 && !Modifier.isStatic(it.modifiers) && (it.name == getter || it.name.startsWith("$getter$"))
        } ?: throw NoSuchMethodException("${javaClass.name} has no $getter")
    return call(method, this) as T
}

/** Calls [read] and returns null if the object has no such property. */
fun <T> Any.readOrNull(name: String): T? =
    try {
        read(name)
    } catch (_: NoSuchMethodException) {
        null
    }

/** Returns the value of field [name] on this object, or null if neither its class nor any superclass declares the field. */
fun Any.field(name: String): Any? {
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

/** Returns true if [type], a superclass or a directly or indirectly implemented interface has the name [name]. */
fun implements(type: Class<*>?, name: String): Boolean =
    type != null && (type.name == name || implements(type.superclass, name) || type.interfaces.any { implements(it, name) })

/** Invokes [method] on [owner] and rethrows exceptions from the method without wrapping them. Pass null as the receiver for a static method. */
fun call(method: Method, owner: Any?, vararg arguments: Any?): Any? {
    method.isAccessible = true
    try {
        return method.invoke(owner, *arguments)
    } catch (failure: InvocationTargetException) {
        throw failure.cause ?: failure
    }
}
