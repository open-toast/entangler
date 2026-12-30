# Harness API

| Type | Contract |
|---|---|
| `Harness` | Name, title, installation setup, payload reading, reply rendering, and whether the agent reads a reply before a tool call |
| `HookPayload`, `BackgroundTask` | What a hook sends: event, session, subagent, directory, tool name and input, stop state and background tasks, and the whole object as `raw` for a harness whose format is its own |
| `ToolCall`, `Replacement` | Tool behavior: a shell command, a read, a write, replacements, an unpredictable change, or an operation the worker does not track |
| `HookReply`, `HookOutput` | What a hook prints |
| `Event`, `Moment` | Session, actor, working directory, tool, changed/read paths, proposed content, stop state, tool output and an identifier for detecting duplicate events |
| `Answer` | Agent advice, stop hold and a notice for the person using the harness |
| `Setup`, `Hook`, `Layout`, `Server` | Settings location and layout, event handlers with the harness's name for each event, timeouts, optional MCP registration, and the content of a file that is installed whole |

`HookHarness` turns a `HookPayload` into an `Event`. A subclass implements `call(tool, input)`, which decodes the tool's input with `decode` and a `@Serializable` class of its own, or with `shell`, `read`, `write`, `edit` and `multiEdit` for inputs shaped like Claude Code's. The input is a `JsonObject` that the harness passes along and decodes, which needs no `@Suppress`: [`NoRawJson`](../buildSrc/README.md#json-trees) reports reading into the tree, not carrying it. A payload with a field of the wrong type produces no event. A tool input of the wrong shape is treated as a call that changes nothing. `agent_id` identifies a subagent; `background_tasks` identifies running subagents. Replies use `hookSpecificOutput.additionalContext`; holds use `decision: block` unless `holdsWithContext` is enabled. `NOTHING` is `{}`.

To add a harness:

1. Implement `Harness`, directly or through `HookHarness`.
2. Register the class in `META-INF/services/com.toasttab.entangler.harness.Harness`.
3. Add the module to the worker's `runtimeOnly` dependencies, or put its jar in the installation's [`extensions/`](../extensions/README.md).

A harness may run command hooks from another harness's settings alongside its own. `Setup.given` lists the environment variables it passes to hooks, taken from its `Command` handlers. At startup, the worker writes these variables and their harness names to `given` beside its socket. When one is set, the launcher skips hooks for other harnesses. Only the harness running the session reports it to the worker, without installed hooks referring to other harnesses. A harness started by another harness's shell command does not inherit those variables and reports a separate session.

`Setup.layout` determines how a harness is installed:

| Layout | What `install` writes | What `uninstall` removes |
|---|---|---|
| `BY_EVENT` | A handler for each hook, in groups under the hook's event in the JSON settings file | The handlers, and the file if entangler owns it and it contains nothing else |
| `BY_NAME` | The hooks as the set named `entangler` in a JSON file that names its sets | The set, and the file under the same conditions |
| `WHOLE` | `Setup.content` as a file, for a harness that loads code instead of hook settings. The code implements the hooks; they are not written separately | The file |

A `WHOLE` file belongs to entangler when its first line matches the first line of `Setup.content`. That line must be a comment identifying entangler and must stay unchanged between versions. `install` and `reinstall` overwrite matching files. If the first line differs, they leave the file untouched and `install` reports this. The content refers to the launcher as `~/.entangler/bin/entangle` without other installation details.

`Main` discovers harnesses with `ServiceLoader`. MCP selects the first harness whose setup includes an MCP tool handler. `Setup.tellsEveryCall` is true when an after-tool hook has no matcher.

The module's test fixtures provide `await`, the shared helper for tests that wait for another thread or process.
