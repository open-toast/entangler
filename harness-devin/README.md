# Devin harness

`Devin` implements [Harness](../harness-api/README.md) through `HookHarness` and registers through `META-INF/services`.

| Event | Transport | Timeout |
|---|---|---|
| Session start, prompt | Launcher | 15 s |
| Before `edit`, `write`, `MultiEdit`, `exec` | Launcher | 30 s |
| After every tool call | Launcher | 5 s |
| Stop | Launcher | 60 s |

Reads `read` paths and `write`, `edit` and `MultiEdit` destinations. Proposed writes and replacements can be analyzed before the edit. `exec` calls use `tool_input.workdir` as their working directory when present, and when a payload omits `cwd` the launcher supplies `DEVIN_PROJECT_DIR`, which the hook command names, or else its working directory.

A held stop uses `decision: block` with a reason. See [installation](../README.md#install) and [settings locations](../bin/README.md#state-on-disk).
