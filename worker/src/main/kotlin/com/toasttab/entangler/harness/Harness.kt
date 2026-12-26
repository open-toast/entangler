package com.toasttab.entangler.harness

import kotlinx.serialization.json.JsonObject
import java.nio.file.Path

internal interface Harness {
    val name: String

    val title: String

    val setup: Setup

    /** Returns the event described by the hook payload, or null if the worker ignores it. */
    fun event(payload: JsonObject): Event?

    fun reply(event: Event, answer: Answer): String
}

internal enum class Moment(
    val label: String
) {
    SESSION_START("SessionStart"),
    PROMPT("UserPromptSubmit"),
    BEFORE_TOOL("PreToolUse"),
    AFTER_TOOL("PostToolUse"),
    STOP("Stop"),
}

internal class Event(
    val harness: Harness,
    val moment: Moment,
    val session: String,
    val cwd: Path?,
    val tool: String?,
    val command: String?,
    val edited: List<Path>,
    val read: Path?,
    val held: Boolean,
    val proposed: (current: String?) -> String?,
)

internal data class Answer(
    val advice: String? = null,
    val hold: String? = null,
    val notice: String? = null
)

internal class Setup(
    val directory: String,
    val file: String,
    val owned: Boolean,
    val hooks: List<Hook>,
    val server: Server?,
    val changed: String,
) {
    val tellsEveryCall = hooks.any { it.moment == Moment.AFTER_TOOL && it.matcher == null }
}

internal class Hook(
    val moment: Moment,
    val matcher: String?,
    val handler: Handler
)

internal sealed interface Handler {
    val timeout: Int
}

internal class Command(
    override val timeout: Int
) : Handler

internal class Http(
    override val timeout: Int
) : Handler

internal class McpTool(
    override val timeout: Int,
    vararg val fields: String
) : Handler

internal class Server(
    val file: String,
    val entry: String
)

internal const val NOTHING = "{}"
