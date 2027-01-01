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

package com.toasttab.entangler.analyzer.detekt.tool

import java.net.URLClassLoader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

internal class PluginLoaders {
    private val loaders = ConcurrentHashMap<String, PluginLoader>()

    fun shared(name: String, load: () -> URLClassLoader): PluginLoader =
        checkNotNull(loaders.compute(name) { _, loader -> (loader ?: PluginLoader(name, load())).also { it.users.incrementAndGet() } })

    fun forget(plugins: PluginLoader?) {
        if (plugins == null) {
            return
        }
        var unused = false
        loaders.computeIfPresent(plugins.name) { _, loader ->
            unused = loader.users.decrementAndGet() == 0
            loader.takeUnless { unused }
        }
        if (unused) {
            plugins.loader.close()
        }
    }

    companion object {
        val OF_CLASS_LOADER = PluginLoaders()
    }
}

/**
 * Change [users] only inside the map's `compute` or `computeIfPresent` for [name]. Otherwise the last user can
 * remove the loader while another setup acquires it.
 */
internal class PluginLoader(
    val name: String,
    val loader: URLClassLoader
) {
    val users = AtomicInteger()
}
