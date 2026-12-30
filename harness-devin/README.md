# Devin harness

`Devin` implements [Harness](../harness-api/README.md) through `HookHarness` and registers through `META-INF/services`.

| Event | Transport | Timeout |
|---|---|---|
| Session start, prompt | Launcher | 15 s |
| Before `edit`, `write`, `MultiEdit`, `exec` | Launcher | 30 s |
| After every tool call | Launcher | 5 s |
| Stop | Launcher | 60 s |

Reads `read` paths and `write`, `edit` and `MultiEdit` destinations. Proposed writes and replacements can be analyzed before the edit. `exec` calls use `tool_input.workdir` as their working directory when present, and when a payload omits `cwd` the launcher supplies `DEVIN_PROJECT_DIR`, which the hook command names, or else its working directory.

Devin's hooks carry no subagent id and no subagent-stop event, so the worker assigns every file to the session. Replies after a subagent's tool calls still reach that subagent.

Devin loads hooks from both user configuration and installed plugins. If both define the hooks, each event arrives twice. Events are marked with `tool_use_id`, `prompt_id`, `source` and `stop_hook_active`; the worker returns an empty reply for a duplicate received within five seconds.

Devin's `config.json` may hold comments and trailing commas. `install` leaves such a file untouched and reports this, because rewriting it would lose them.

A held stop uses `decision: block` with a reason. See [installation](../README.md#install) and [settings locations](../bin/README.md#state-on-disk).
