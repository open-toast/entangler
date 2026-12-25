# Spotless bridge

Deserializes and runs the build's configured Spotless steps inside its Spotless libraries. [Sync](../docs/sync.md#spotless-steps) owns serialization and path relocation; each step retains its configured versions, properties and rule sets.

## Execution

1. Normalize content to Unix line endings and run each step in order. A throwing step leaves content unchanged.
2. Ask successful steps for remaining lints. Retry a throwing step on final content if later steps changed it, so lint locations match that content.
3. Return lints or failures, then restore the requested line endings.

Step instances are pooled by serialized-step ID, checkout and relocated files. Each instance serves one request at a time; concurrent requests can deserialize separate instances. Adding a new key when 64 keys are retained releases the idle pool.

## Protocol

Uses the [shared bridge contract](../worker/README.md#analyzer-isolation-and-bridge-contract) inside Spotless's class loader.

| Request keys | Values |
|---|---|
| `content`, `path`, `root` | Proposed content, real file path and checkout path (`String`) |
| `ending` | Output line-ending string |
| `steps` | Ordered maps described below |

| Step keys | Values |
|---|---|
| `name`, `id` | Step name and serialized-state ID (`String`) |
| `bytes` | Serialized step (`ByteArray`) |
| `local` | Checkout-relative path to replacement absolute path (`Map<String, String>`) |
| `file` | Optional content-copy path, supplied instead of `path` for a step that reads disk |

| Reply keys | Values |
|---|---|
| `content` | Final content (`String`) |
| `changed` | Names of steps that rewrote it (`List<String>`) |
| `lints` | Rows of strings: step, line, code, detail |
| `failed` | Rows of strings: step, reason |
| `unable` | Alone: why a step could not be deserialized (`String`) |

The buf step ignores supplied content and reads its path, so the worker provides a content copy. Spotless's ktlint adapter requires the real file to exist. It stops at the first uncorrectable lint and discards that step's corrections; other steps can still change the file.
