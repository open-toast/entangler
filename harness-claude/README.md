# Claude Code harness

`ClaudeCode` implements [Harness](../harness-api/README.md) through `HookHarness`.

| Event | Transport | Timeout |
|---|---|---|
| Session start, prompt | Launcher | 15 s |
| Before `Edit`, `Write`, `MultiEdit`, `Bash` | HTTP | 30 s |
| After every tool call | HTTP | 5 s |
| Stop, subagent stop | HTTP | 60 s |

The harness reads paths from `Read` calls and destinations from `Write`, `Edit` and `MultiEdit` calls. The worker can analyze proposed writes and replacements before the edit. Subagent events carry `agent_id`.

A held stop uses `hookSpecificOutput.additionalContext` without a blocking decision. See [installation](../README.md#install) and [settings locations](../bin/README.md#state-on-disk).
