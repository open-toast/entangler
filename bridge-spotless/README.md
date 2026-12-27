# Spotless bridge

Runs the build's configured Spotless steps inside its own Spotless libraries. [Sync](../sync/README.md#spotless-steps) serializes the steps; this bridge reads them back with their versions, properties and rule sets.

## A run

1. Convert content to Unix line endings and apply steps in order. A throwing step leaves its input unchanged.
2. Ask successful steps for uncorrectable lints. Retry a throwing step on the final content when later steps changed it, so reported lines match.
3. Return content with the requested line endings, lints and failures. An exception while reporting lints fails the step; a Spotless version without the lint API returns no lints.

Instances are pooled by step, checkout and referenced local files. Each serves one request at a time; concurrent requests deserialize separate instances. At 64 keys, needing another drops idle instances. An instance in use stays open.

Spotless's buf step reads a disk copy supplied by the worker. Its ktlint step needs the real file to exist and drops its own fixes at the first uncorrectable lint; other steps retain theirs.

Implements [SpotlessProtocol](../bridge-protocol/src/main/kotlin/com/toasttab/entangler/bridge/protocol/Spotless.kt).
