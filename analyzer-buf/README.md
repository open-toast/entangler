# buf analyzer

Runs the build's buf executable on the plugin's workspace and checks formatting when the build requires it. Registered as the analyzer `buf`. It has no tool half. The analyzer starts a buf process for each run.

`BufAnalyzer` sends a workspace archive to buf’s standard input. The archive replaces the file with the content under analysis without writing that content to disk. See [sync](../sync/README.md#buf) for the workspace contents.

| Run | Result |
|---|---|
| `buf lint` reports violations in the file | A finding for each violation, using buf’s rule |
| The file does not compile and a generated workspace directory is missing from every worktree | `DEGRADED`, naming the directories |
| The build enforces formatting and the file compiles | `buf format` on the file alone, and a `format` finding at the first line that differs |
| buf cannot run, or does not finish in 60 s | `FAILED`, with buf’s first output line |

A run’s fingerprint includes the executable, workspace file, arguments, whether the build requires formatting, and the names and contents of the other workspace files.

`format` rewrites the file with `buf format` when the build checks formatting with buf and Spotless does not cover the file.

## Sync half

`analyzer-buf/sync` contains `BufReader`. This [reader](../sync/README.md#readers) runs in the synced build and reports the executable, configuration and generated workspace. See [what the model holds](../sync/README.md#buf). `BufSections` reads the section back into this module's wiring types.
