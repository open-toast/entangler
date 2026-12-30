# pi harness

`Pi` implements [Harness](../harness-api/README.md) through `HookHarness` for [pi](https://pi.dev), the terminal coding agent. pi loads extensions rather than configured hooks. The installed extension, [`entangler.ts`](src/main/resources/com/toasttab/entangler/harness/pi/entangler.ts), runs the launcher for each event below with a hook payload and passes its output to the model.

| pi event | Moment | Transport | Timeout |
|---|---|---|---|
| `session_start` | Session start | Launcher | 15 s |
| `before_agent_start` | Prompt | Launcher | 15 s |
| `tool_call` for `bash`, `write`, `edit` | Before a tool call | Launcher | 30 s |
| `tool_result` for every tool | After a tool call | Launcher | 5 s |
| `agent_before_settle` with `outcome` `completed` | Stop | Launcher | 60 s |

Failed runs report no stop, and pi fires no `agent_before_settle` for cancelled runs. If the launcher is missing, fails, prints no JSON object or exceeds its timeout, pi treats the reply as empty and continues as it would without the extension. On timeout, the extension terminates the launcher and its child processes.

| Payload field | From |
|---|---|
| `hook_event_name` | The Claude Code event name for the moment |
| `session_id` | `ctx.sessionManager.getSessionId()` |
| `cwd` | `ctx.cwd` |
| `tool_name`, `tool_input` | `toolName` and `input`: `bash` reads `command`; `read` reads `path`; `write` reads `path`, `content`; `edit` reads `path` and `edits`, each an `oldText` and a `newText` |
| `tool_use_id` | `toolCallId`. The worker uses this to answer once for duplicate tool calls, such as those reported by an extension loaded from two places |
| `stop_hook_active` | Whether the extension already continued the run since the last prompt |

| Moment | What the extension does with the reply |
|---|---|
| Session start | Keeps `additionalContext` for the next prompt |
| Prompt | Combines the saved context and `additionalContext` into one `message` of type `entangler`. The model reads this message; the user does not see it |
| Before a tool call | Nothing. pi can only block the call here, so the worker defers its response until after the call |
| After a tool call | Adds `additionalContext` to the result's `content` as a text part, and preserves its `structuredContent` |
| Stop | On `decision: block`, appends the `reason` as a `custom_message` entry and returns `continue: true`, once for a prompt |
| Any | Shows `systemMessage` to the user with `ctx.ui.notify` when pi has a UI. Print and JSON modes have no UI |

The worker predicts an `edit` by applying replacements in order, matching each `oldText` in the file. pi also matches text that differs in line endings, trailing spaces or typographic quotes and dashes. The worker reads the file after those edits rather than analyzing them in advance.

## Subagents

pi 1.12.0 has no subagents of its own. An extension can add them, and the `subagent` example that ships with pi starts each subagent as a separate `pi --mode json -p --no-session` process. That process also loads this extension with its own session id. Its events and environment do not identify the parent session, so the worker treats it as a separate session. The subagent owns its files and receives replies after its tool calls. The worker can hold its stop for findings in those files. The parent reports the `subagent` tool call. That call reads and writes no files the worker tracks.

## Installation

`install` writes the extension to `~/.pi/agent/extensions/entangler.ts`, where pi finds it for every project. The file's first line marks it as entangler's. If a file at that path has a different first line, `install` leaves it untouched and reports the mismatch. If you use a different agent directory (`PI_CODING_AGENT_DIR` or `--agent-dir`), copy or link the extension into that directory's `extensions/` so pi can load it. See [installation](../README.md#install) and [settings locations](../bin/README.md#state-on-disk).

Checked against pi 1.12.0.
