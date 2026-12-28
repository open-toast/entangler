# Spotless analyzer

Runs Spotless as the build runs it: the steps of each format that covers the file, as the build configured them. Registered as the analyzer `spotless`, the cheapest to run, and the first asked to format a file.

| Half | Sources | Runs in |
|---|---|---|
| Planning: `SpotlessAnalyzer` | `src` | The worker's class loader |
| Settings: `SpotlessSettings` | `src`, package `settings` | The worker's class loader, shared with the tool half |
| Tool: `SpotlessTool` | `tool`, built as `analyzer-spotless-tool.jar` | A class loader over the Spotless jars the build loaded, the Kotlin library and SLF4J |

See the [analyzer API](../analyzer-api/README.md#the-two-halves-of-an-analyzer) for how the halves talk.

## Planning

The nearest project with a format that covers the file supplies the formats. Spotless is skipped with a note when the last sync could not read a format's steps, when a format reads files in another encoding than UTF-8, or when a jar the steps need is gone.

A run is named by its steps, the files they name and every `.editorconfig` from the file's directory up to the top of the file system, present or not. A change to one of those names a new run, and the tool half has its formatters [read them again](#settings-files) while the class loader stays.

- Each format that covers the file is one request. A format with a step that reads the file it is handed gets a copy that holds the content.
- A lint is a finding under the step's code. A file a format would rewrite has a `format` finding at the first line that differs, which names the steps.
- A reply that is `UNABLE` or names a failed step makes the check `FAILED`, which withholds the file's findings.
- `format` applies each format in turn and keeps the lints that formatting cannot correct.

## Tool half

`SpotlessTool` runs the steps of one format inside the build's own Spotless libraries. [Sync](../sync/README.md#spotless-steps) serializes the steps; the tool half reads them back with their versions, properties and rule sets.

### A run

1. Convert content to Unix line endings and apply steps in order. A throwing step leaves its input unchanged.
2. Ask successful steps for uncorrectable lints. Retry a throwing step on the final content when later steps changed it, so reported lines match.
3. Reply with the content in the requested line endings as the rewrite, the names of the steps that changed it, and a finding for each lint and each step that failed. An exception while reporting lints fails the step; a Spotless version without the lint API returns no lints.

A reply with a failed step is `UNSURE`. A step that cannot be read makes the reply `UNABLE`, with nothing formatted.

Instances are pooled by step, checkout and referenced local files. Each serves one request at a time; concurrent requests deserialize separate instances. At 64 keys, needing another drops idle instances. An instance in use stays open.

### Settings files

A step, and the formatter Spotless loads for it, keeps what it has parsed of a settings file: ktlint keeps every `.editorconfig` it has read for as long as its classes are loaded. Each request names the settings files that could apply to its file with a name for their content. When one holds something else than at the request before, the tool half waits for running requests, drops every pooled instance and closes Spotless's class loaders for the formatters, so the next request reads the files again. The tool half's own class loader and Spotless stay loaded.

Spotless's buf step reads a disk copy supplied by the planning half. Its ktlint step needs the real file to exist and drops its own fixes at the first uncorrectable lint; other steps retain theirs.

## Sync half

`analyzer-spotless/sync` holds `SpotlessReader`, the [reader](../sync/README.md#readers) that runs in the synced build and reports its formats and libraries, and shares the serialized steps between projects; see [what the model holds](../sync/README.md#spotless-steps). `SpotlessSections` reads the section back into this module's wiring types.
