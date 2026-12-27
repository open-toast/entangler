# Claude Code harness

`ClaudeCode` implements [Harness](../harness-api/README.md) through `HookHarness` and registers through `META-INF/services`.

| Event | Transport | Timeout |
|---|---|---|
| Session start, prompt | Launcher | 15 s |
| Before `Edit`, `Write`, `MultiEdit`, `Bash` | HTTP | 30 s |
| After every tool call | HTTP | 5 s |
| Stop, subagent stop | HTTP | 60 s |

Reads `Read` paths and `Write`, `Edit` and `MultiEdit` destinations. Proposed writes and replacements can be analyzed before the edit. Subagent events carry `agent_id`.

A held stop uses `hookSpecificOutput.additionalContext` without a blocking decision. See [installation](../README.md#install) and [settings locations](../bin/README.md#state-on-disk).
