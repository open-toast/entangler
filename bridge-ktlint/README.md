# Ktlint bridge

Runs ktlint as Spotless does: all rule sets on the classpath, with the repository's `.editorconfig` as defaults. It retains rule providers and up to four engines keyed by settings content; new settings clear the engine map when it reaches that limit. Requests may overlap.

Unlike a stock command-line invocation, it receives source in memory and keeps engines between requests. It formats once and considers the file clean only if formatting leaves it unchanged and reports no error. Otherwise it lints the original content for positions. This checks Spotless's formatting contract without writing the file.

## Protocol

The bridge implements `Function<Map<String, Any?>, Map<String, Any?>>` inside ktlint's class loader.

| Request keys | Meaning |
|---|---|
| `content`, `path` | Proposed source and real file path |
| `editorConfig`, `settings` | `.editorconfig` path and a name for its content |
| `format` | Rewrite instead of checking: the reply is `formatted`, the content as Spotless would write it, and `errors`, the errors formatting cannot correct |

| Reply keys | Meaning |
|---|---|
| `clean` | Formatting leaves content unchanged and reports no error |
| `errors` | Line, column, rule and detail for each lint error in content that is not clean |

`bin/entangle verify` compares nothing for ktlint. Detekt and lint have stock entry points beside their bridges; ktlint directly uses Spotless's format-then-check behavior. `bench/consistency.py` compares concurrent answers with answers obtained alone, including ktlint, rather than comparing with a separate stock invocation.
