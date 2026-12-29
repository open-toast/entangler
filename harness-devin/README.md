# Devin harness

`Devin` implements [Harness](../harness-api/README.md) through `HookHarness` and registers through `META-INF/services`.

| Event | Transport | Timeout |
|---|---|---|
| Session start, prompt | Launcher | 15 s |
| Before `edit`, `write`, `MultiEdit`, `exec` | Launcher | 30 s |
| After every tool call | Launcher | 5 s |
| Stop | Launcher | 60 s |

Reads `read` paths and `write`, `edit` and `MultiEdit` destinations. Proposed writes and replacements can be analyzed before the edit. `exec` calls use `tool_input.workdir` as their working directory when present, and when a payload omits `cwd` the launcher supplies `DEVIN_PROJECT_DIR`, which the hook command names, or else its working directory.

Devin's hooks carry no subagent id and none fires when a subagent ends, so every file is the session's. What the worker tells after a subagent's tool call still goes to the subagent.

Devin loads hooks from its user configuration and from installed plugins, so a person with both gets each event twice. An event is marked with its `tool_use_id`, `prompt_id`, `source` and `stop_hook_active`, and the worker answers a marked event told again within five seconds with nothing.

Devin's `config.json` may hold comments and trailing commas. `install` leaves such a file alone and says so, since writing it again would lose them.

A held stop uses `decision: block` with a reason. See [installation](../README.md#install) and [settings locations](../bin/README.md#state-on-disk).
