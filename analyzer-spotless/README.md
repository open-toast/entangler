# Spotless analyzer

Runs the build's configured Spotless steps for each format that covers the file. The worker registers it as `spotless`. It is the cheapest analyzer and the first the worker asks to format a file.

| Half | Sources | Runs in |
|---|---|---|
| Planning: `SpotlessAnalyzer` | `src` | The worker's class loader |
| Settings: `SpotlessSettings` | `src`, package `settings` | The worker's class loader, shared with the tool half |
| Tool: `SpotlessTool` | `tool`, built as `analyzer-spotless-tool.jar` | A class loader over the Spotless jars the build loaded, the Kotlin library and SLF4J |

See the [analyzer API](../analyzer-api/README.md#the-two-halves-of-an-analyzer) for communication between the halves.

## Planning

The nearest project with a matching format supplies the formats. The worker skips Spotless and reports the reason if the last sync could not read a format’s steps, a format uses an encoding other than UTF-8, or a required jar is missing. A file no synced format covers is not covered, unless its build is [not synced as the checkout is](../sync/README.md#when-a-sync-runs): it is then skipped with `a build script changed since the build was synced: whether a Spotless format covers the file is known once it is synced again`, the sync is asked for, and `format` says the same.

A run’s identity includes its steps, referenced files and every possible `.editorconfig` location from the file’s directory to the filesystem root, including missing files. The tool half makes its formatters [read them again](#settings-files) while keeping its class loader loaded.

- Each format that covers the file is one request. A format with a step that reads the supplied file gets a copy containing the content.
- Each lint produces a finding under the step’s code. If a format would rewrite the file, a `format` finding names the steps and points to the first changed line.
- If a reply is `UNABLE` or reports a failed step, the check returns `FAILED` and withholds the file’s findings.
- `format` applies each format in turn and keeps the lints that formatting cannot correct.

### A ratchet

A format the build has Spotless `ratchetFrom` a commit is checked as Spotless 8.12.0 checks it.

- The commit to compare with is where the named commit's history and the checked-out commit's part, or the named commit when they share none. If git says it has no commit by that name, by the exit of `rev-parse --verify --quiet`, the worker skips Spotless with a note: the build's Spotless tasks fail too.
- A file whose content is what that commit has for it is not checked and has no findings, and `format` leaves it as it is. So is a file git neither tracks nor would, being told to ignore it.
- A git that could not be started, had not ended in ten seconds or failed has said none of this. Nothing is kept of it, the file's run fails with a note that git did not say whether Spotless checks the file, and the worker plans the file again as it does one a build unsettled. `format` says it was unable.
- Within a span of work git is asked once about a directory, whatever the number of its files that are planned: what the commit holds there, and for a file the commit lacks what git tracks there and which of the directory's untracked files it is told to ignore. A file that was not in the directory then is asked about alone. The content of a file the commit holds is named by the worker when git says that it stores the file as it is written, and by a `hash-object` of its own otherwise, which changes the content as the repository has git change it.
- Git stores a file as it is written when `check-attr` says that none of `text`, `eol`, `crlf`, `ident`, `filter` and `working-tree-encoding` is set, unset or given a value for it, and `core.autocrlf` is not set or is off. Git is asked for the attributes once in a span of work for all the files the commit holds in a directory, and for the configuration once for a checkout. The name is then the SHA-1 of the content behind `blob`, its length and a NUL, or the SHA-256 where `extensions.objectformat` says so. A name of another length than the commit's is not used.
- Any other file is checked whole, as its task checks it. Its verdict says so, and the worker then reports every finding in it, [including those it held before the change](../worker/README.md#findings).

### Suppressions

A lint the build has a format leave unreported with `suppressLintsFor` is not a finding. The sync reads each suppression's step, code and file, and the tool half drops the matching lints of a step. Spotless makes a lint of a step's failure too, under the step's name or the failure's class, and a step that fails on a file is left unreported the same way.

## Tool half

`SpotlessTool` runs the steps of one format inside the build's own Spotless libraries. [Sync](../sync/README.md#spotless-steps) serializes the steps; the tool half reads them back with their versions, properties and rule sets.

### A run

1. Convert content to Unix line endings and apply steps in order. If a step throws, leave its input unchanged.
2. Ask successful steps for uncorrectable lints. If a step threw and later steps changed the content, retry it on the final content so reported line numbers match.
3. Reply with the content in the requested line endings as the rewrite, the names of the steps that changed it, and a finding for each lint and each step that failed. An exception while reporting lints fails the step; a Spotless version without the lint API returns no lints.

A reply with a failed step is `UNSURE`. If the tool half cannot read a step, it returns `UNABLE` without formatting anything.

Instances are pooled by step, checkout and referenced local files. Each instance serves one request at a time. Concurrent requests deserialize separate instances. Once the pool has 64 keys, adding another removes idle instances. An instance in use stays open.

### Settings files

Steps and the formatters Spotless loads for them cache parsed settings: ktlint keeps every `.editorconfig` it has read for as long as its classes are loaded. Each request identifies the settings files that could apply to its file and their contents. When a settings file changes between requests, the tool half waits for running requests, drops every pooled instance and closes Spotless's formatter class loaders. The next request reads the files again. The tool half's own class loader and Spotless stay loaded.

Spotless's buf step reads a disk copy supplied by the planning half. Its ktlint step needs the real file to exist and discards its own fixes at the first uncorrectable lint; other steps retain theirs.

## Sync half

`analyzer-spotless/sync` contains `SpotlessReader`. This [reader](../sync/README.md#readers) runs in the synced build, reports its formats and libraries, and shares serialized steps between projects. See [what the model holds](../sync/README.md#spotless-steps). `SpotlessSections` reads the section back into this module's wiring types.
