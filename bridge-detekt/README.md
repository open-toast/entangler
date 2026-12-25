# Detekt bridge

Runs detekt on a Kotlin file held in memory, and keeps the rules, plugin class loaders and compiler setup between runs. Running the rules, suppression, path filters and baseline matching are all detekt's own code.

- A syntax-only setup can serve several requests at once. Requests for a type-resolution setup take turns, and one that fails closes the setup, so the next builds it again.
- A type-resolution run also returns the file's syntax error or its compiler errors, and runs no rules on a file that has any. That is how the worker knows not to trust lint on content that does not compile.
- `SEALED_INHERITOR_IN_DIFFERENT_MODULE` is ignored, because the file is analyzed beside its own compiled module.

## Protocol

The bridge implements `DetektProtocol` from [bridge-protocol](../bridge-protocol/README.md), which documents the request and the reply.

The worker reports issues of severity `Error` that are not suppressed, and marks the result degraded when there are compiler errors. The baseline is applied on every request. Sibling source files cannot be passed in.
