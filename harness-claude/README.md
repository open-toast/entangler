# Claude Code harness

`ClaudeCode` implements [Harness](../harness-api/README.md) over `HookHarness`. It reads `Read`, `Write`, `Edit` and `MultiEdit`, including proposed edit content. Its setup uses launcher hooks for session start and prompt, and HTTP for tool calls, stop and subagent stop, reporting every tool call. A held stop or subagent stop is printed as `hookSpecificOutput.additionalContext` with no `decision`: Claude Code continues on it and shows the person no blocking error.

The module registers `ClaudeCode` in `META-INF/services/com.toasttab.entangler.harness.Harness`. A new harness provides the same payload, reply and setup contract in its own module.
