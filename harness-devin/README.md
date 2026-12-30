# Devin harness

`Devin` implements [Harness](../harness-api/README.md) through `HookHarness`.

| Event | Transport | Timeout |
|---|---|---|
| Session start, prompt | Launcher | 15 s |
| Before `edit`, `write`, `MultiEdit`, `exec` | Launcher | 30 s |
| After every tool call | Launcher | 5 s |
| Stop | Launcher | 60 s |

The harness reads paths from `read` calls and destinations from `write`, `edit` and `MultiEdit` calls. The worker can analyze proposed writes and replacements before the edit.

- `exec` calls use `tool_input.workdir` as their working directory when present.
- When a payload omits `cwd`, the launcher uses `DEVIN_PROJECT_DIR`, as configured by the hook command. If that variable is unavailable, it uses its own working directory.

Devin's hooks carry no subagent id and no subagent-stop event, so the worker assigns every file to the session. Replies after a subagent's tool calls still reach that subagent.

Devin loads hooks from both user configuration and installed plugins. If both define the hooks, each event arrives twice. The worker uses `tool_use_id`, `prompt_id`, `source` and `stop_hook_active` to detect duplicates. It returns an empty reply for a duplicate received within five seconds.

Devin's `config.json` may contain comments and trailing commas. `install` leaves files with comments or trailing commas untouched and reports that it skipped them, because rewriting it would lose them.

A held stop uses `decision: block` with a reason. See [installation](../README.md#install) and [settings locations](../bin/README.md#state-on-disk).
