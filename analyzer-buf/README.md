# buf analyzer

Runs the build's buf executable on the plugin's workspace and checks formatting when the build requires it. Registered as the analyzer `buf`. It has no tool half: buf is a process, started once per run.

`BufAnalyzer` sends buf the workspace as an archive on its input, with the content under analysis in place of the file, so the content is never written to disk. See [sync](../sync/README.md#buf) for the workspace contents.

| Run | Result |
|---|---|
| `buf lint` reports violations in the file | A finding for each, under buf's rule |
| The file does not compile and a generated workspace directory is missing from every worktree | `DEGRADED`, naming the directories |
| The build enforces formatting and the file compiles | `buf format` on the file alone, and a `format` finding at the first line that differs |
| buf cannot run, or does not finish in 60 s | `FAILED`, with the first line buf wrote |

A run's fingerprint names the executable, the workspace file, the arguments, whether the build formats, and the names and contents of the other workspace files.

`format` rewrites the file with `buf format` when the build checks formatting with buf and Spotless does not cover the file.

## Sync half

`analyzer-buf/sync` holds `BufReader`, the [reader](../sync/README.md#readers) that runs in the synced build and reports the executable, the configuration and the workspace the plugin makes; see [what the model holds](../sync/README.md#buf). `BufSections` reads the section back into this module's wiring types.
