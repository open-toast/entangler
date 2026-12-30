# pi harness

`Pi` implements [Harness](../harness-api/README.md) through `HookHarness` for [pi](https://pi.dev), the terminal coding agent, and registers through `META-INF/services`. pi loads extensions rather than configured hooks. The installed extension, [`entangler.ts`](src/main/resources/com/toasttab/entangler/harness/pi/entangler.ts), runs the launcher for each event below with a payload in the hook format and passes its output to the model.

| pi event | Moment | Transport | Timeout |
|---|---|---|---|
| `session_start` | Session start | Launcher | 15 s |
| `before_agent_start` | Prompt | Launcher | 15 s |
| `tool_call` for `bash`, `write`, `edit` | Before a tool call | Launcher | 30 s |
| `tool_result` for every tool | After a tool call | Launcher | 5 s |
| `agent_before_settle` with `outcome` `completed` | Stop | Launcher | 60 s |

Failed runs report no stop, and pi fires no `agent_before_settle` for cancelled runs. If the launcher is missing, fails, prints no JSON object or exceeds its timeout, pi treats the reply as empty and continues as it would without the extension. On timeout, the launcher and the processes it started are terminated.

| Payload field | From |
|---|---|
| `hook_event_name` | The moment, as Claude Code names it |
| `session_id` | `ctx.sessionManager.getSessionId()` |
| `cwd` | `ctx.cwd` |
| `tool_name`, `tool_input` | `toolName` and `input`: `bash` reads `command`; `read` reads `path`; `write` reads `path`, `content`; `edit` reads `path` and `edits`, each an `oldText` and a `newText` |
| `tool_use_id` | `toolCallId`, which identifies duplicate tool calls, such as those reported by an extension loaded from two places, so the worker answers once |
| `stop_hook_active` | Whether the extension already continued the run since the last prompt |

| Moment | What the extension does with the reply |
|---|---|
| Session start | Keeps `additionalContext` for the next prompt |
| Prompt | Returns what it kept and `additionalContext` as one `message` of the type `entangler`, which the model reads and the person is not shown |
| Before a tool call | Nothing. pi can only block the call here, so the worker defers its response until after the call |
| After a tool call | Adds `additionalContext` to the result's `content` as a text part, and keeps its `structuredContent` |
| Stop | On `decision: block`, appends the `reason` as a `custom_message` entry and returns `continue: true`, once for a prompt |
| Any | Shows `systemMessage` to the person with `ctx.ui.notify` where pi has a UI. Print and JSON modes have none |

The worker predicts an `edit` by applying replacements in order, matching each `oldText` in the file. pi also matches text that differs in line endings, trailing spaces or typographic quotes and dashes. Those edits are not analyzed before they run; the worker reads the file afterward.

## Subagents

pi 1.12.0 has no subagents of its own. An extension can add them, and the `subagent` example that ships with pi starts each as a separate `pi --mode json -p --no-session` process. That process also loads this extension with its own session id. Its events and environment do not identify the parent session, so the worker treats it as a separate session. It owns its files, receives replies after its tool calls, and can be held at stop for its files. The parent reports the `subagent` tool call, which reads and writes no files the worker tracks.

## Installation

`install` writes the extension to `~/.pi/agent/extensions/entangler.ts`, where pi finds it for every project. The file's first line marks it as entangler's. If a file at that path has a different first line, `install` leaves it untouched and reports this. A pi whose agent directory is elsewhere (`PI_CODING_AGENT_DIR` or `--agent-dir`) loads the extension once it is copied or linked into that directory's `extensions/`. See [installation](../README.md#install) and [settings locations](../bin/README.md#state-on-disk).

Checked against pi 1.12.0.
