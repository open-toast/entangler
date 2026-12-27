# Codex harness

`Codex` implements [Harness](../harness-api/README.md) through `HookHarness` and registers through `META-INF/services`.

| Event | Transport | Timeout |
|---|---|---|
| Session start | Launcher | 15 s |
| Prompt | MCP | 10 s |
| Before `Bash`, `apply_patch` | MCP | 30 s |
| After `Bash`, `apply_patch` | MCP | 10 s |
| Stop | MCP | 60 s |

Parses added and updated paths from `apply_patch` without predicting content. Tool hooks cover shell commands and patches only. Installed hooks pass no subagent id and include no subagent-stop event. A held stop uses `decision: block` with a reason.

Hooks require trust in each Codex home. See [installation](../README.md#install) and [settings locations](../bin/README.md#state-on-disk).
