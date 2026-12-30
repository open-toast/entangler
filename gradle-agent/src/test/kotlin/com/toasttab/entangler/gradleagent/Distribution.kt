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

package com.toasttab.entangler.gradleagent

import java.lang.instrument.ClassFileTransformer
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path

internal val gradleHome: Path = Path.of(System.getProperty("entangler.gradleHome"))

internal val gradleVersion: String =
    jarsIn("lib")
        .map { it.fileName.toString() }
        .first { it.startsWith("gradle-core-") }
        .removePrefix("gradle-core-")
        .removeSuffix(".jar")

private val gradleJars: Array<URL> =
    (jarsIn("lib") + jarsIn("lib/plugins"))
        .map { it.toUri().toURL() }
        .toTypedArray()

private fun jarsIn(directory: String): List<Path> =
    Files.list(gradleHome.resolve(directory)).use { files ->
        files
            .filter { it.fileName.toString().endsWith(".jar") }
            .sorted()
            .toList()
    }

internal class DaemonLoader(
    private val transformer: ClassFileTransformer?
) : URLClassLoader(gradleJars, getPlatformClassLoader()) {
    override fun findClass(name: String): Class<*> {
        val internal = name.replace('.', '/')
        val shipped = shipped(internal)
        val defined = transformer?.transform(this, internal, null, null, shipped) ?: shipped
        return defineClass(name, defined, 0, defined.size)
    }

    fun shipped(internal: String): ByteArray =
        (getResourceAsStream("$internal.class") ?: throw ClassNotFoundException(internal)).use { it.readBytes() }

    fun type(name: String): Class<*> =
        Class.forName(name.replace('/', '.'), true, this)

    fun fake(type: String, answer: (String, List<Any?>) -> Any?): Any =
        Proxy.newProxyInstance(this, arrayOf(type(type)), Answers(type, answer))
}

private class Answers(
    private val type: String,
    private val answer: (String, List<Any?>) -> Any?
) : InvocationHandler {
    override fun invoke(proxy: Any, method: Method, arguments: Array<Any?>?): Any? =
        when (method.name) {
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === arguments?.first()
            "toString" -> type
            else -> answer(method.name, arguments.orEmpty().toList())
        }
}

internal val patched = DaemonLoader(GradleTransformer(knownGradle.getValue(gradleVersion), Record(null, 0)))

internal val stock = DaemonLoader(null)

internal fun Class<*>.static(name: String, vararg arguments: Any?): Any? =
    invoke(declaredMethods.first { it.name == name && fits(it, arguments) }, null, arguments)

internal fun Any.call(name: String, vararg arguments: Any?): Any? =
    invoke(javaClass.methods.first { it.name == name && fits(it, arguments) }, this, arguments)

private fun fits(method: Method, arguments: Array<out Any?>): Boolean =
    method.parameterCount == arguments.size &&
        method.parameterTypes.zip(arguments).all { (type, argument) -> argument == null || type.isInstance(argument) }

private fun invoke(method: Method, target: Any?, arguments: Array<out Any?>): Any? {
    method.isAccessible = true
    return try {
        method.invoke(target, *arguments)
    } catch (thrown: InvocationTargetException) {
        throw thrown.targetException
    }
}

internal fun chainRule(loader: DaemonLoader, chain: String, ruleClass: Class<*>): Any {
    val rule = loader.type("org.gradle.internal.action.DefaultConfigurableRule").static("of", ruleClass)
    return loader.type(chain).static("createAction", rule, null)!!
}

internal fun ruleClassOf(action: Any): Any? {
    val rules = action.call("getRules")!!.call("getConfigurableRules") as List<*>
    return rules.single()!!.call("getRuleClass")
}
