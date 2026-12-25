# Ktlint bridge

Runs ktlint as Spotless does: all rule sets on the classpath, with the repository's `.editorconfig` as defaults and the properties the build sets on top. It retains rule providers and up to four engines keyed by settings; new settings clear the engine map when it reaches that limit. Requests may overlap.

Overrides follow Spotless's adapter: a name is a property of a rule on the classpath, one of ktlint's general properties, or `ktlint_<rule set>` or `ktlint_<rule set>_<rule>`. Other names are dropped. With any override, the code style is `intellij_idea` unless the `.editorconfig` or an override sets it.

Unlike a stock command-line invocation, it receives source in memory and keeps engines between requests. It formats once and considers the file clean only if formatting leaves it unchanged and reports no error. Otherwise it lints the original content for positions. This checks Spotless's formatting contract without writing the file.

## Protocol

The bridge implements `Function<Map<String, Any?>, Map<String, Any?>>` inside ktlint's class loader.

| Request keys | Meaning |
|---|---|
| `content`, `path` | Proposed source and real file path |
| `editorConfig`, `overrides`, `settings` | `.editorconfig` path, the build's properties by name, and a name for both |
| `format` | Rewrite instead of checking: the reply is `formatted`, the content as Spotless would write it, and `errors`, the errors formatting cannot correct |

| Reply keys | Meaning |
|---|---|
| `clean` | Formatting leaves content unchanged and reports no error |
| `errors` | Line, column, rule and detail for each lint error in content that is not clean |

`bin/entangle verify` compares nothing for ktlint. Detekt and lint have stock entry points beside their bridges; ktlint directly uses Spotless's format-then-check behavior. `bench/consistency.py` compares concurrent answers with answers obtained alone, including ktlint, rather than comparing with a separate stock invocation. `KtlintBridgeTest` holds the override behavior to Spotless's.
