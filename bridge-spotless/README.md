# Spotless bridge

Runs the Spotless steps the build configured, inside the build's own Spotless libraries. A [sync](../sync/README.md#spotless-steps) serializes the steps and this bridge reads them back, so each step keeps the versions, properties and rule sets the build gave it.

## What a run does

1. Converts the content to Unix line endings and applies each step in order. If a step throws, the content passes through it unchanged.
2. Asks each step that succeeded for the lints it could not fix. If later steps changed the content, a step that threw is tried once more on the final content, so the lines it reports match.
3. Returns the lints and failures, and puts the requested line endings back.

Step instances are pooled by step, checkout and the files the step refers to there. An instance serves one request at a time, and a second request at the same moment reads back an instance of its own. When 64 keys are pooled and another is needed, the idle instances are dropped.

## Protocol

Requests and replies follow [bridge-protocol](../bridge-protocol/README.md).

| Request keys | Values |
|---|---|
| `content`, `path`, `root` | The new content, the file's real path and the checkout path (`String`) |
| `ending` | The line ending to return (`String`) |
| `steps` | The steps in order, each a map as below |

| Step keys | Values |
|---|---|
| `name`, `id` | Step name and a hash of its serialized state (`String`) |
| `bytes` | The serialized step (`ByteArray`) |
| `local` | Paths relative to the checkout, mapped to the absolute paths to use (`Map<String, String>`) |
| `file` | For a step that reads the disk: the path of a copy of the content, used instead of `path` |

| Reply keys | Values |
|---|---|
| `content` | The final content (`String`) |
| `changed` | Names of the steps that rewrote it (`List<String>`) |
| `lints` | Rows of strings: step, line, code, detail |
| `failed` | Rows of strings: step, reason |
| `unable` | Sent alone: why a step could not be read back (`String`) |

Two steps need the disk. Spotless's buf step ignores the content it is given and reads the path, so the worker gives it a copy. Spotless's ktlint step needs the real file to exist. It also stops at the first lint it cannot fix and drops its own fixes, while the other steps still apply theirs.
