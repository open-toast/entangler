package com.toasttab.entangler

import com.toasttab.entangler.harness.HookEvent
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.State

private const val EDIT_LINES = 40

@State(Scope.Benchmark)
class HookEventBenchmark {
    private val before = "        logger.info { \\\"count=\$count\\\" }\\n".repeat(EDIT_LINES)
    private val after = "        logger.debug { \\\"count=\$count\\\" }\\n".repeat(EDIT_LINES)
    private val payload =
        """{"hook_event_name":"PreToolUse","session_id":"0b0c4e8e-5c0f-4c59-a8f6-1f2d7f1b9a10","cwd":"/repo","tool_name":"Edit",""" +
            """"tool_input":{"file_path":"/repo/orders/src/main/java/com/example/orders/Totals.kt","old_string":"$before","new_string":"$after"}}"""
    private val file =
        "package com.example.orders\n\nclass Totals {\n    fun log(count: Int) {\n" + before.replace("\\\"", "\"").replace("\\n", "\n") +
            "    }\n}\n"

    @Benchmark
    fun parse(): Any =
        HookEvent.parse("claude", parseObject(payload)!!)

    @Benchmark
    fun parseAndApply(): String? =
        HookEvent.parse("claude", parseObject(payload)!!).proposedContent(file)
}
