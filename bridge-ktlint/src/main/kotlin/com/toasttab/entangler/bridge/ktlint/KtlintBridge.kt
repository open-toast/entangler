package com.toasttab.entangler.bridge.ktlint

import com.pinterest.ktlint.cli.ruleset.core.api.RuleSetProviderV3
import com.pinterest.ktlint.rule.engine.api.Code
import com.pinterest.ktlint.rule.engine.api.EditorConfigDefaults
import com.pinterest.ktlint.rule.engine.api.EditorConfigOverride
import com.pinterest.ktlint.rule.engine.api.KtLintRuleEngine
import com.pinterest.ktlint.rule.engine.api.LintError
import com.pinterest.ktlint.rule.engine.core.api.AutocorrectDecision
import com.pinterest.ktlint.rule.engine.core.api.RuleId
import com.pinterest.ktlint.rule.engine.core.api.RuleProvider
import com.pinterest.ktlint.rule.engine.core.api.RuleSetId
import com.pinterest.ktlint.rule.engine.core.api.editorconfig.CODE_STYLE_PROPERTY
import com.pinterest.ktlint.rule.engine.core.api.editorconfig.END_OF_LINE_PROPERTY
import com.pinterest.ktlint.rule.engine.core.api.editorconfig.EXPERIMENTAL_RULES_EXECUTION_PROPERTY
import com.pinterest.ktlint.rule.engine.core.api.editorconfig.EditorConfigProperty
import com.pinterest.ktlint.rule.engine.core.api.editorconfig.INDENT_SIZE_PROPERTY
import com.pinterest.ktlint.rule.engine.core.api.editorconfig.INDENT_STYLE_PROPERTY
import com.pinterest.ktlint.rule.engine.core.api.editorconfig.INSERT_FINAL_NEWLINE_PROPERTY
import com.pinterest.ktlint.rule.engine.core.api.editorconfig.MAX_LINE_LENGTH_PROPERTY
import com.pinterest.ktlint.rule.engine.core.api.editorconfig.RuleExecution
import com.pinterest.ktlint.rule.engine.core.api.editorconfig.createRuleExecutionEditorConfigProperty
import com.pinterest.ktlint.rule.engine.core.api.editorconfig.createRuleSetExecutionEditorConfigProperty
import com.pinterest.ktlint.rule.engine.core.api.propertyTypes
import java.nio.file.Files
import java.nio.file.Path
import java.util.ServiceLoader
import java.util.concurrent.ConcurrentHashMap
import java.util.function.Function

/**
 * A ktlint bridge that runs every rule set on the classpath with the repository's `.editorconfig` as defaults and the build's
 * properties as overrides, matching Spotless. Calls may overlap.
 *
 * Each request supplies `content`, the file's real path in `path`, the path to `.editorconfig` in `editorConfig`, the build's
 * `overrides` keyed by property name with string or null values, and a `settings` key identifying both the config file
 * contents and the overrides.
 *
 * The reply sets `clean` to true only if formatting leaves the content unchanged and reports no errors. Otherwise, `errors`
 * gives the line, column, rule and details of each lint error.
 *
 * With `format` set, the reply contains `formatted`, the content Spotless would write, and `errors`, the errors ktlint can't
 * fix. These errors cause Spotless to fail instead of rewriting the file. Each error appears once, at its position in
 * `formatted`.
 */
public class KtlintBridge : Function<Map<String, Any?>, Map<String, Any?>> {
    private val providers: Set<RuleProvider> =
        ServiceLoader.load(RuleSetProviderV3::class.java, javaClass.classLoader).flatMap { it.getRuleProviders() }.toSet()
    private val engines = ConcurrentHashMap<String, KtLintRuleEngine>()

    override fun apply(request: Map<String, Any?>): Map<String, Any?> {
        val content = request["content"] as String
        val overrides = (request["overrides"] as? Map<*, *>).orEmpty().entries.associate { (name, value) -> name as String to value as String? }
        val engine = engine(Path.of(request["editorConfig"] as String), overrides, request["settings"] as String)
        val path = Path.of(request["path"] as String)
        val code = Code.fromSnippetWithPath(content, path)
        if (request["format"] == true) {
            return format(engine, code, path)
        }
        if (formatsToItself(engine, code, content)) {
            return mapOf("clean" to true, "errors" to emptyList<List<String>>())
        }
        val errors = mutableListOf<List<String>>()
        engine.lint(code) { errors += described(it) }
        return mapOf("clean" to false, "errors" to errors)
    }

    private fun described(error: LintError): List<String> =
        listOf(error.line.toString(), error.col.toString(), error.ruleId.value, error.detail.replace('\n', ' '))

    /**
     * Lint the formatted code again because ktlint reports the same error on each formatting pass and its position can change
     * between passes.
     */
    private fun format(engine: KtLintRuleEngine, code: Code, path: Path): Map<String, Any?> {
        val during = mutableListOf<List<String>>()
        val formatted =
            engine.format(code, true, true) { error ->
                if (!error.canBeAutoCorrected) {
                    during += described(error)
                }
                AutocorrectDecision.ALLOW_AUTOCORRECT
            }
        if (during.isEmpty()) {
            return mapOf("formatted" to formatted, "errors" to during)
        }
        val left = mutableListOf<List<String>>()
        engine.lint(Code.fromSnippetWithPath(formatted, path)) { error ->
            if (!error.canBeAutoCorrected) {
                left += described(error)
            }
        }
        return mapOf("formatted" to formatted, "errors" to left.ifEmpty { during.distinct() })
    }

    private fun formatsToItself(engine: KtLintRuleEngine, code: Code, content: String): Boolean {
        var failed = false
        val formatted =
            try {
                engine.format(code, true, true) {
                    failed = true
                    throw FirstError()
                }
            } catch (failure: Exception) {
                if (!failed) {
                    throw failure
                }
                return false
            }
        return formatted == content
    }

    private fun engine(editorConfig: Path, overrides: Map<String, String?>, settings: String): KtLintRuleEngine {
        engines[settings]?.let { return it }
        if (engines.size >= ENGINE_LIMIT) {
            engines.clear()
        }
        return engines.computeIfAbsent(settings) {
            val defaults =
                if (Files.exists(editorConfig)) {
                    EditorConfigDefaults.load(editorConfig, providers.propertyTypes())
                } else {
                    EditorConfigDefaults.EMPTY_EDITOR_CONFIG_DEFAULTS
                }
            KtLintRuleEngine(providers, defaults, overriding(defaults, overrides), true, editorConfig.fileSystem)
        }
    }

    private fun overriding(defaults: EditorConfigDefaults, overrides: Map<String, String?>): EditorConfigOverride {
        if (overrides.isEmpty()) {
            return EditorConfigOverride.EMPTY_EDITOR_CONFIG_OVERRIDE
        }
        val known = (providers.flatMap { it.createNewRuleInstance().usesEditorConfigProperties } + EVERY_FILE).associateBy { it.name }
        val styled = CODE_STYLE in overrides || defaults.value.sections.any { CODE_STYLE in it.properties }
        val all = if (styled) overrides else overrides + (CODE_STYLE to SPOTLESS_CODE_STYLE)
        val properties = all.mapNotNull { (name, value) -> (known[name] ?: execution(name))?.let { it to value } }
        return if (properties.isEmpty()) {
            EditorConfigOverride.EMPTY_EDITOR_CONFIG_OVERRIDE
        } else {
            EditorConfigOverride.from(
                *properties.toTypedArray()
            )
        }
    }

    private fun execution(name: String): EditorConfigProperty<*>? {
        if (!name.startsWith(EXECUTION_PREFIX)) {
            return null
        }
        val parts = name.removePrefix(EXECUTION_PREFIX).split('_', limit = 2)
        return if (parts.size == 1) {
            RuleSetId(parts[0]).createRuleSetExecutionEditorConfigProperty(RuleExecution.enabled)
        } else {
            RuleId("${parts[0]}:${parts[1]}").createRuleExecutionEditorConfigProperty(RuleExecution.enabled)
        }
    }
}

private class FirstError : RuntimeException() {
    override fun fillInStackTrace(): Throwable =
        this
}

private const val ENGINE_LIMIT = 4
private const val CODE_STYLE = "ktlint_code_style"
private const val SPOTLESS_CODE_STYLE = "intellij_idea"
private const val EXECUTION_PREFIX = "ktlint_"
private val EVERY_FILE: List<EditorConfigProperty<*>> =
    listOf(
        CODE_STYLE_PROPERTY,
        END_OF_LINE_PROPERTY,
        INDENT_SIZE_PROPERTY,
        INDENT_STYLE_PROPERTY,
        INSERT_FINAL_NEWLINE_PROPERTY,
        MAX_LINE_LENGTH_PROPERTY,
        EXPERIMENTAL_RULES_EXECUTION_PROPERTY,
    )
