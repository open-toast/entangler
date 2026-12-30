# Antigravity harness

`Antigravity` implements [Harness](../harness-api/README.md) directly for the Antigravity CLI, `agy`. Antigravity uses its own format for hook payloads and the hooks file.

| Antigravity event | Moment | Transport | Timeout |
|---|---|---|---|
| `SessionStart` | Session start | Launcher | 15 s |
| `PreInvocation`, first model call of a run | Prompt | Launcher | 15 s |
| `PreToolUse` for `write_file`, `edit_file`, `run_command` | Before a tool call | Launcher | 30 s |
| `PostToolUse` for every tool | After a tool call | Launcher | 5 s |
| `Stop` with `terminationReason` `NO_TOOL_CALL` | Stop, or subagent stop in a subagent's conversation | Launcher | 60 s |

Other events, later model calls within a run, and stops for cancelled or failed runs produce no worker event.

A subagent runs in a separate conversation with the same hooks as its parent. The worker attributes its tool calls and stop to the subagent, so the subagent receives replies and continues when the worker holds its stop. The parent's run ends while a subagent is still at work (`Stop` with `fullyIdle` false) and begins again when the subagent reports back.

| Payload field | Use |
|---|---|
| `conversationId`, `rootConversationId` | The session. If the IDs differ, the conversation belongs to a subagent of the root conversation |
| `cwd`, else the first of `workspacePaths` | The session's directory. A hook runs in the directory of its `hooks.json` |
| `toolCall.name`, `toolCall.args` | `run_command` reads `CommandLine`; `read_file` reads `Path`; `write_file` reads `Path`, `Content`, `Append`; `edit_file` reads `Path`, `Target`, `Replacement` |
| `result` | Tool output |
| `continuationActive` | Whether a hook already kept the run from ending |

| Moment | Reply |
|---|---|
| Session start, prompt | `injectSteps` with one `systemMessage` |
| Before a tool call | `{}`. Antigravity can only allow or refuse the call here, so the worker defers its response until after the call |
| After a tool call | `overwriteResult`: the tool output, a blank line, and the worker response |
| Stop | `decision: continue` with the hold as `reason`, else `decision: stop` |

Antigravity cannot display notices intended only for the user, so the harness omits them. The worker cannot predict file changes from either of these calls:

- A `write_file` call that appends.
- An `edit_file` call without a target and replacement.

The installer writes the hooks to a set named `entangler` in `~/.gemini/config/hooks.json`. See [installation](../README.md#install) and [settings locations](../bin/README.md#state-on-disk).
