# Codex harness

`Codex` implements [Harness](../harness-api/README.md) through `HookHarness`.

| Event | Transport | Timeout |
|---|---|---|
| Session start | Launcher | 15 s |
| Prompt | MCP | 10 s |
| Before `Bash`, `apply_patch` | MCP | 30 s |
| After `Bash`, `apply_patch` | MCP | 10 s |
| Stop | MCP | 60 s |

The harness parses added and updated paths from `apply_patch` without predicting content. Tool hooks cover shell commands and patches only. Installed hooks pass no subagent id and include no subagent-stop event. Tool hooks pass `tool_use_id`: the worker returns an empty reply for a second event of the same tool call and moment received within five seconds. A held stop uses `decision: block` with a reason.

You must trust the hooks in each Codex home. See [installation](../README.md#install) and [settings locations](../bin/README.md#state-on-disk).
