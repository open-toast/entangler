# Harness API

| Type | Contract |
|---|---|
| `Harness` | Name, title, installation setup, payload reading, reply rendering, and whether the agent reads a reply before a tool call |
| `HookPayload`, `BackgroundTask` | Hook input: event, session, subagent, directory, tool name and input, stop state and background tasks. `raw` contains the whole object for harnesses with a custom format |
| `ToolCall`, `Replacement` | Tool behavior: a shell command, a read, a write, replacements, an unpredictable change, or an operation the worker does not track |
| `HookReply`, `HookOutput` | Hook output |
| `Event`, `Moment` | Session, actor, working directory, tool, changed/read paths, proposed content, stop state, tool output and an identifier for detecting duplicate events |
| `Answer` | Agent advice, stop hold and a notice for the person using the harness |
| `Setup`, `Hook`, `Layout`, `Server` | Settings location and layout, event handlers using the harness's event names, timeouts, optional MCP registration, and content for a complete file installation |

`HookHarness` converts a `HookPayload` to an `Event`. Subclasses must implement `call(tool, input)` to decode tool input. Use `decode` with a custom `@Serializable` class, or use `shell`, `read`, `write`, `edit` and `multiEdit` for inputs in Claude Code's format. Passing and decoding the `JsonObject` input requires no [`NoRawJson`](../buildSrc/README.md#json-trees) suppression.

If a payload field has the wrong type, the harness produces no event. If tool input has the wrong structure, the harness treats the call as making no changes.

`agent_id` identifies a subagent; `background_tasks` identifies running subagents.

Replies use `hookSpecificOutput.additionalContext`; holds use `decision: block` unless `holdsWithContext` is enabled. `NOTHING` is `{}`.

To add a harness:

1. Implement `Harness`, directly or through `HookHarness`.
2. Register the class in `META-INF/services/com.toasttab.entangler.harness.Harness`.
3. Add the module to the worker's `runtimeOnly` dependencies, or put its jar in the installation's [`extensions/`](../extensions/README.md).

A harness may run command hooks from another harness's settings alongside its own. `Setup.given` lists the environment variables it passes to hooks, taken from its `Command` handlers. At startup, the worker writes these variables and their harness names to `given` beside its socket. When any of these variables is set, the launcher skips hooks for other harnesses. A harness started by another harness's shell command does not inherit those variables and reports a separate session.

An event that names no session is handled under, and logged as, `unnamed <harness> session in <directory>`: sessions of different harnesses or in different directories that name none do not share files or what they were told.

`Setup.layout` determines how a harness is installed:

| Layout | What `install` writes | What `uninstall` removes |
|---|---|---|
| `BY_EVENT` | A handler for each hook, grouped by event in the JSON settings file | The handlers, and the file if entangler owns it and it contains nothing else |
| `BY_NAME` | The hooks in a set named `entangler` in a JSON file with named sets | The set, and the file under the same conditions |
| `WHOLE` | `Setup.content` as a complete file for a harness that loads code instead of hook settings. The code implements the hooks | The file |

A `WHOLE` file belongs to entangler when its first line matches the first line of `Setup.content`. That line must be a comment identifying entangler and must stay unchanged between versions. `install` and `reinstall` overwrite files with a matching first line. If the first line differs, they leave the file untouched and `install` reports the mismatch. The content refers to the launcher as `~/.entangler/bin/entangle` without other installation details.

`Main` discovers harnesses with `ServiceLoader`. MCP selects the first harness with an MCP tool handler in its setup. `Setup.tellsEveryCall` is true when an after-tool hook has no matcher.

The module's test fixtures provide `await`, the shared helper for tests that wait for another thread or process.
