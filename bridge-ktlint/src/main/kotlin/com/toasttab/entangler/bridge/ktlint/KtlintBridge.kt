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
import java.util.function.Function

/**
 * A ktlint bridge that uses the same settings as Spotless, with every rule set on the classpath and defaults from the
 * repository's `.editorconfig`.
 *
 * Pass the file content, the file's real path and the `.editorconfig` path.
 *
 * The first result is `dirty` if formatting would change the content, otherwise `clean`. Each lint error follows as a separate
 * `line<TAB>column<TAB>rule<TAB>detail` entry.
 */
public class KtlintBridge : Function<Array<String>, Array<String>> {
    private val providers: Set<RuleProvider> =
        ServiceLoader.load(RuleSetProviderV3::class.java, javaClass.classLoader).flatMap { it.getRuleProviders() }.toSet()
    private var engine: Pair<String, KtLintRuleEngine>? = null

    @Synchronized
    override fun apply(input: Array<String>): Array<String> {
        val (content, path, editorConfig) = input
        val engine = engine(Path.of(editorConfig))
        val code = Code.fromSnippetWithPath(content, Path.of(path))
        val errors = ArrayList<String>()
        engine.lint(code) { error ->
            errors += "${error.line}\t${error.col}\t${error.ruleId.value}\t${error.detail.replace('\n', ' ')}"
        }
        val clean = errors.isEmpty() && engine.format(code, true, true) { AutocorrectDecision.ALLOW_AUTOCORRECT } == content
        return (listOf(if (clean) "clean" else "dirty") + errors).toTypedArray()
    }

    private fun engine(editorConfig: Path): KtLintRuleEngine {
        val stamp = if (Files.exists(editorConfig)) "$editorConfig:${Files.getLastModifiedTime(editorConfig).toMillis()}" else ""
        engine?.takeIf { it.first == stamp }?.let { return it.second }
        val defaults =
            if (stamp.isEmpty()) {
                EditorConfigDefaults.EMPTY_EDITOR_CONFIG_DEFAULTS
            } else {
                EditorConfigDefaults.load(editorConfig, providers.propertyTypes())
            }
        val created = KtLintRuleEngine(providers, defaults, EditorConfigOverride.EMPTY_EDITOR_CONFIG_OVERRIDE, true, editorConfig.fileSystem)
        engine = stamp to created
        return created
    }
}
