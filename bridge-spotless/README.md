# Spotless bridge

Runs a Spotless format as the build configured it. Each step is the object the build made: the sync writes it out, and the bridge reads it back inside a class loader over the Spotless jars the build itself loaded. Nothing about a step is interpreted here, so what ktlint or any other step does with its version, properties and rule sets is Spotless's own doing.

It follows Spotless's check of a file:

1. Each step formats what the one before it left. A step that throws leaves the content as it found it.
2. A step that formatted without throwing is asked what it still reports.
3. A step that threw is asked again with the final content when later steps changed it, so what it reports is placed there.
4. What a step throws is either lints, which are reported, or something else, which means the step could not work on the content at all.

Steps are kept between requests by step, checkout and the files they read, and a step serves one request at a time. When 64 such sets are kept, all are let go.

## Protocol

The bridge implements `Bridge`, a `Function` from a `Request` to a `Reply`, inside the class loader that holds Spotless. Both are `Map<String, Any?>` with values of JDK types, the only classes the worker and a bridge share.

| Request keys | Meaning |
|---|---|
| `content`, `path` | Proposed content and the file's real path |
| `root` | The checkout the file is in, where a step's own files are read |
| `ending` | The line ending the format leaves |
| `steps` | In the format's order: `name`, `id`, `bytes` as the sync wrote the step, `local`, the file to read for each file of the checkout the step names, and optionally `file`, a file that holds the content, handed to the step in place of `path` |

| Reply keys | Meaning |
|---|---|
| `content` | The file as the format leaves it |
| `changed` | The names of the steps that rewrote it |
| `lints` | Step, line, code and detail of what a step reports and cannot correct |
| `failed` | Step and reason, for a step that could not work on the content |
| `unable` | Alone in the reply: why a step could not be read |

The `buf` step formats the file at the path it is handed and ignores the content, so the worker gives that step a `file`. ktlint as Spotless calls it reads the file at `path` before taking the content, so the file has to exist. Spotless stops ktlint at the first error it cannot correct, so a file has at most one lint from that step, and none of that step's corrections.
