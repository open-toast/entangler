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

package com.toasttab.entangler.analyzer.detekt.settings

/**
 * Detekt settings for one file. The request's environment identifies the configuration, rule jars and classpath.
 *
 * @property full whether to enable type resolution
 * @property errorsOnly whether to report only syntax and compiler errors and skip all rules. Requires type resolution.
 * @property own the current contents of the other files the build's detekt task analyzes with this file. Rules see them as
 *     source, and they always take precedence over all other inputs during resolution.
 * @property beside the current contents of other files in the module. These take precedence over the classpath during
 *     resolution.
 * @property configs the configuration files in the order detekt reads them
 * @property buildUponDefaultConfig whether to extend detekt's default configuration
 * @property plugins the rule jars
 * @property pluginsName an identifier for the contents of the rule jars
 * @property classpath the compile classpath for the file's source set
 * @property friends entries on [classpath] whose internal declarations the file can access
 * @property jvmTarget the JVM target, or null to use detekt's default
 * @property compiler additional compiler settings for the file's source set. Only requests with type resolution use these
 *     settings.
 * @property baseline the baseline of findings to exclude, or null for no exclusions
 * @property sought whether to check each unresolved name for a declaration visible to the file in a library on
 *     [classpath]. Requires type resolution.
 * @property withheld classes to exclude from resolution because their source files changed after compilation. Each path is
 *     relative to the class directory or jar root, omits the extension and excludes nested classes too.
 */
class DetektSettings(
    val full: Boolean,
    val errorsOnly: Boolean,
    val own: List<DetektSource>,
    val beside: List<DetektSource>,
    val configs: List<String>,
    val buildUponDefaultConfig: Boolean,
    val plugins: List<String>,
    val pluginsName: String,
    val classpath: List<String>,
    val friends: List<String>,
    val jvmTarget: String?,
    val compiler: DetektCompiler,
    val baseline: String?,
    val sought: Boolean,
    val withheld: List<String>,
) {
    constructor(
        full: Boolean,
        errorsOnly: Boolean,
        own: List<DetektSource>,
        beside: List<DetektSource>,
        configs: List<String>,
        buildUponDefaultConfig: Boolean,
        plugins: List<String>,
        pluginsName: String,
        classpath: List<String>,
        friends: List<String>,
        jvmTarget: String?,
        compiler: DetektCompiler,
        baseline: String?,
        sought: Boolean,
    ) : this(
        full,
        errorsOnly,
        own,
        beside,
        configs,
        buildUponDefaultConfig,
        plugins,
        pluginsName,
        classpath,
        friends,
        jvmTarget,
        compiler,
        baseline,
        sought,
        emptyList(),
    )

    constructor(
        full: Boolean,
        errorsOnly: Boolean,
        own: List<DetektSource>,
        beside: List<DetektSource>,
        configs: List<String>,
        buildUponDefaultConfig: Boolean,
        plugins: List<String>,
        pluginsName: String,
        classpath: List<String>,
        friends: List<String>,
        jvmTarget: String?,
        compiler: DetektCompiler,
        baseline: String?,
    ) : this(
        full,
        errorsOnly,
        own,
        beside,
        configs,
        buildUponDefaultConfig,
        plugins,
        pluginsName,
        classpath,
        friends,
        jvmTarget,
        compiler,
        baseline,
        false,
    )
}

/**
 * Compiler settings from a source set's Kotlin compile task, excluding the classpath and JVM
 * target.
 *
 * @property languageVersion the Kotlin language version. A null value here or in [apiVersion]
 *     selects the corresponding compiler default.
 * @property arguments compiler arguments, including opt-ins and explicit API mode
 * @property plugins compiler plugin JARs
 * @property pluginOptions plugin options in the form `plugin:<plugin id>:<key>=<value>`
 * @property pluginsWhole whether all plugin JARs are present. If any are missing, no plugins are
 *     loaded.
 */
class DetektCompiler(
    val languageVersion: String?,
    val apiVersion: String?,
    val arguments: List<String>,
    val plugins: List<String>,
    val pluginOptions: List<String>,
    val pluginsWhole: Boolean,
) {
    companion object {
        /** The compiler defaults without any settings from a compile task. */
        val PLAIN = DetektCompiler(null, null, emptyList(), emptyList(), emptyList(), true)
    }
}

/**
 * The pattern for the compiler's unresolved reference message. The first capture group holds the unresolved name. The
 * analyzer and the tool each compile the pattern because their class loaders load separate copies of Kotlin's `Regex`
 * class.
 */
const val UNRESOLVED_REFERENCE = """Unresolved reference:? '?(\w+)"""

/** A file's [content] and its checkout-relative path [relPath]. */
class DetektSource(
    val relPath: String,
    val content: String
)
