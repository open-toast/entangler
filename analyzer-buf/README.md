# buf analyzer

Runs buf as the build's buf plugin runs it: the build's own executable lints the workspace the plugin gives it, and checks how the file is formatted when the build has it do that. Registered as the analyzer `buf`. It has no tool half: buf is a process, started once per run.

`BufAnalyzer` sends buf the workspace as an archive on its input, with the content under analysis in place of the file, so the content is never written to disk. Which files make up the workspace is in [sync](../sync/README.md#buf).

| Run | Result |
|---|---|
| `buf lint` reports violations in the file | A finding for each, under buf's rule |
| The file does not compile and a directory of the workspace that a build makes is in no worktree | `DEGRADED`, naming the directories |
| The build enforces formatting and the file compiles | `buf format` on the file alone, and a `format` finding at the first line that differs |
| buf cannot run, or does not finish in 60 s | `FAILED`, with the first line buf wrote |

A run's fingerprint names the executable, the workspace file, the arguments, whether the build formats, and the names and contents of the other files of the workspace.

`format` rewrites the file with `buf format` when the build has buf check formatting, for a file Spotless does not cover.

## Sync half

`analyzer-buf/sync` holds `BufReader`, the [reader](../sync/README.md#readers) that runs in the synced build and reports the executable, the configuration and the workspace the plugin makes; see [what the model holds](../sync/README.md#buf). `BufSections` reads the section back into this module's wiring types.
