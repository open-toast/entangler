# Detekt bridge

Runs detekt on a Kotlin file held in memory, and keeps the rules, plugin class loaders and compiler setup between runs. Running the rules, suppression, path filters and baseline matching are all detekt's own code.

- A syntax-only setup can serve several requests at once. Requests for a type-resolution setup take turns, and one that fails closes the setup, so the next builds it again.
- A type-resolution run also returns the file's syntax error or its compiler errors, and runs no rules on a file that has any. That is how the worker knows not to trust lint on content that does not compile.
- `SEALED_INHERITOR_IN_DIFFERENT_MODULE` is ignored, because the file is analyzed beside its own compiled module.

## Protocol

Requests and replies follow [bridge-protocol](../bridge-protocol/README.md).

| Request keys | Values |
|---|---|
| `setup`, `limit`, `full` | Setup ID (`String`), how many setups to keep (`Int`), type resolution (`Boolean`) |
| `basePath`, `relPath`, `content` | Checkout path, the file's relative path and its source (`String`) |
| `configs`, `buildUponDefaultConfig` | Config paths (`List<String>`) and whether they build on detekt's defaults (`Boolean`) |
| `plugins`, `pluginsName` | Rule jar paths (`List<String>`) and a hash of their content (`String`) |
| `classpath`, `friends`, `jvmTarget` | Dependency and friend paths (`List<String>`), JVM target (`String`, nullable) |
| `baseline` | Baseline path (`String`, nullable) |

| Reply keys | Values |
|---|---|
| `issues` | Rows of strings: rule, message, line, column, severity, suppressed |
| `errors` | Rows of strings: line, column and message of the syntax error or of each compiler error |
| `reused` | Whether an earlier request built this setup (`Boolean`) |

The worker reports issues of severity `Error` that are not suppressed, and marks the result degraded when there are compiler errors. The baseline is applied on every request. Sibling source files cannot be passed in.

| Maintenance request | Reply |
|---|---|
| `command=trim`, `full`, `idleMillis: Long`, `keep: Int` | `closed: Int`. Closes idle setups, then the least recently used beyond `keep` |
| `command=count`, `full` | `count: Int`, the setups kept for that mode |
