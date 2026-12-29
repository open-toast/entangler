# pi harness

`Pi` implements [Harness](../harness-api/README.md) through `HookHarness` for [pi](https://pi.dev), the terminal coding agent, and registers through `META-INF/services`. pi has no hooks to configure. It loads extensions, so what is installed is the extension [`entangler.ts`](src/main/resources/com/toasttab/entangler/harness/pi/entangler.ts), which runs the launcher for each event below with a payload in the hook format and gives the model what the launcher prints.

| pi event | Moment | Transport | Timeout |
|---|---|---|---|
| `session_start` | Session start | Launcher | 15 s |
| `before_agent_start` | Prompt | Launcher | 15 s |
| `tool_call` for `bash`, `write`, `edit` | Before a tool call | Launcher | 30 s |
| `tool_result` for every tool | After a tool call | Launcher | 5 s |
| `agent_before_settle` with `outcome` `completed` | Stop | Launcher | 60 s |

A run that failed tells no stop, and pi fires no `agent_before_settle` for one the person cancelled. A launcher that is missing, fails, prints no JSON object or outlasts its timeout is an empty reply, and pi goes on as it would without the extension. A launcher that outlasts its timeout is ended with the processes it started.

| Payload field | From |
|---|---|
| `hook_event_name` | The moment, as Claude Code names it |
| `session_id` | `ctx.sessionManager.getSessionId()` |
| `cwd` | `ctx.cwd` |
| `tool_name`, `tool_input` | `toolName` and `input`: `bash` reads `command`; `read` reads `path`; `write` reads `path`, `content`; `edit` reads `path` and `edits`, each an `oldText` and a `newText` |
| `tool_use_id` | `toolCallId`, which marks a tool call so that one told twice, as by an extension loaded from two places, is answered once |
| `stop_hook_active` | Whether the extension already continued the run since the last prompt |

| Moment | What the extension does with the reply |
|---|---|
| Session start | Keeps `additionalContext` for the next prompt |
| Prompt | Returns what it kept and `additionalContext` as one `message` of the type `entangler`, which the model reads and the person is not shown |
| Before a tool call | Nothing. pi can block a call there and gives the model nothing else to read, so the worker tells nothing then and tells it after the call |
| After a tool call | Adds `additionalContext` to the result's `content` as a text part, and keeps its `structuredContent` |
| Stop | On `decision: block`, appends the `reason` as a `custom_message` entry and returns `continue: true`, once for a prompt |
| Any | Shows `systemMessage` to the person with `ctx.ui.notify` where pi has a UI. Print and JSON modes have none |

An `edit` is taken to make its replacements in order, each where its `oldText` is in the file. pi also matches text that differs in line endings, trailing spaces or typographic quotes and dashes: such an edit is not analyzed before it happens, and the file is read once it has.

## Subagents

pi 1.12.0 has no subagents of its own. An extension can add them, and the `subagent` example that ships with pi starts each as a separate `pi --mode json -p --no-session` process. That process loads this extension too, with a session id of its own, and nothing in its events or environment names the session that started it. So a subagent of that kind is a session of its own: its files are its own, what the worker tells after its tool calls goes to it, and its end is held for its files. The session that started it tells the worker of a call of the `subagent` tool, which reads and writes nothing the worker follows.

## Installation

`install` writes the extension to `~/.pi/agent/extensions/entangler.ts`, where pi finds it for every project. The file's first line marks it as entangler's. One at that path with another first line is left alone, and `install` says so. A pi whose agent directory is elsewhere (`PI_CODING_AGENT_DIR` or `--agent-dir`) loads the extension once it is copied or linked into that directory's `extensions/`. See [installation](../README.md#install) and [settings locations](../bin/README.md#state-on-disk).

Checked against pi 1.12.0.
