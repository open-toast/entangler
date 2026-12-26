# Claude Code harness

`ClaudeCode` implements [Harness](../harness-api/README.md) over `HookHarness`. It reads `Read`, `Write`, `Edit` and `MultiEdit`, including proposed edit content. Its setup uses launcher hooks for session start and prompt, and HTTP for tool calls and stop, reporting every tool call.

The module registers `ClaudeCode` in `META-INF/services/com.toasttab.entangler.harness.Harness`. A new harness provides the same payload, reply and setup contract in its own module.
