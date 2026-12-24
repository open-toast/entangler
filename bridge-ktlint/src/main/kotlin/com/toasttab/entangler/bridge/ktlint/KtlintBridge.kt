package com.toasttab.entangler.bridge.ktlint

import com.pinterest.ktlint.cli.ruleset.core.api.RuleSetProviderV3
import com.pinterest.ktlint.rule.engine.api.Code
import com.pinterest.ktlint.rule.engine.api.EditorConfigDefaults
import com.pinterest.ktlint.rule.engine.api.EditorConfigOverride
import com.pinterest.ktlint.rule.engine.api.KtLintRuleEngine
import com.pinterest.ktlint.rule.engine.core.api.AutocorrectDecision
import com.pinterest.ktlint.rule.engine.core.api.RuleProvider
import com.pinterest.ktlint.rule.engine.core.api.propertyTypes
import java.nio.file.Files
import java.nio.file.Path
import java.util.ServiceLoader
import java.util.concurrent.ConcurrentHashMap
import java.util.function.Function

/**
 * A ktlint bridge that runs every rule set on the classpath with the repository's `.editorconfig` as defaults, matching Spotless.
 * Calls may overlap.
 *
 * Each request supplies `content`, the file's real path in `path`, the path to `.editorconfig` in `editorConfig`, and a `settings`
 * key identifying the config file contents.
 *
 * The reply sets `clean` to true only if formatting leaves the content unchanged and reports no errors. Otherwise, `errors` gives
 * the line, column, rule and details of each lint error.
 *
 * With `format` set, the reply contains `formatted`, the content Spotless would write, and `errors`, the errors ktlint can't fix.
 * These errors cause Spotless to fail instead of rewriting the file.
 */
public class KtlintBridge : Function<Map<String, Any?>, Map<String, Any?>> {
    private val providers: Set<RuleProvider> =
        ServiceLoader.load(RuleSetProviderV3::class.java, javaClass.classLoader).flatMap { it.getRuleProviders() }.toSet()
    private val engines = ConcurrentHashMap<String, KtLintRuleEngine>()

    override fun apply(request: Map<String, Any?>): Map<String, Any?> {
        val content = request["content"] as String
        val engine = engine(Path.of(request["editorConfig"] as String), request["settings"] as String)
        val code = Code.fromSnippetWithPath(content, Path.of(request["path"] as String))
        if (request["format"] == true) {
            return format(engine, code)
        }
        if (formatsToItself(engine, code, content)) {
            return mapOf("clean" to true, "errors" to emptyList<List<String>>())
        }
        val errors = mutableListOf<List<String>>()
        engine.lint(code) { error ->
            errors += listOf(error.line.toString(), error.col.toString(), error.ruleId.value, error.detail.replace('\n', ' '))
        }
        return mapOf("clean" to false, "errors" to errors)
    }

    private fun format(engine: KtLintRuleEngine, code: Code): Map<String, Any?> {
        val errors = mutableListOf<List<String>>()
        val formatted =
            engine.format(code, true, true) { error ->
                if (!error.canBeAutoCorrected) {
                    errors += listOf(error.line.toString(), error.col.toString(), error.ruleId.value, error.detail.replace('\n', ' '))
                }
                AutocorrectDecision.ALLOW_AUTOCORRECT
            }
        return mapOf("formatted" to formatted, "errors" to errors)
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

    private fun engine(editorConfig: Path, settings: String): KtLintRuleEngine {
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
            KtLintRuleEngine(providers, defaults, EditorConfigOverride.EMPTY_EDITOR_CONFIG_OVERRIDE, true, editorConfig.fileSystem)
        }
    }
}

private class FirstError : RuntimeException() {
    override fun fillInStackTrace(): Throwable =
        this
}

private const val ENGINE_LIMIT = 4
