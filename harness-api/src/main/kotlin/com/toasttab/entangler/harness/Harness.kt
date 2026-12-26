package com.toasttab.entangler.harness

import kotlinx.serialization.json.JsonObject
import java.nio.file.Path

/**
 * An adapter that parses hook events, formats replies and configures the harness to reach the worker. The worker receives an
 * [Event] and replies with an [Answer]. Register the implementation in `META-INF/services` so `ServiceLoader` can find it.
 */
interface Harness {
    val name: String

    val title: String

    val setup: Setup

    /** Returns the event described by the hook payload, or null if the worker ignores it. */
    fun event(payload: JsonObject): Event?

    fun reply(event: Event, answer: Answer): String
}

/** The point in a session when a hook fires. Its [label] identifies it in the event log and statistics. */
enum class Moment(
    val label: String
) {
    SESSION_START("SessionStart"),
    PROMPT("UserPromptSubmit"),
    BEFORE_TOOL("PreToolUse"),
    AFTER_TOOL("PostToolUse"),
    STOP("Stop"),
}

class Event(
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

data class Answer(
    val advice: String? = null,
    val hold: String? = null,
    val notice: String? = null
)

class Setup(
    val directory: String,
    val file: String,
    val owned: Boolean,
    val hooks: List<Hook>,
    val server: Server?,
    val changed: String,
) {
    val tellsEveryCall = hooks.any { it.moment == Moment.AFTER_TOOL && it.matcher == null }
}

class Hook(
    val moment: Moment,
    val matcher: String?,
    val handler: Handler
)

/** The way a hook contacts the worker and how many seconds the harness waits for a response. */
sealed interface Handler {
    val timeout: Int
}

class Command(
    override val timeout: Int
) : Handler

/** A hook handler that posts the event to the worker over HTTP on the loopback interface. */
class Http(
    override val timeout: Int
) : Handler

/** A hook handler that calls the worker's MCP tool with the session, its directory and the event [fields] listed here. */
class McpTool(
    override val timeout: Int,
    vararg val fields: String
) : Handler

class Server(
    val file: String,
    val entry: String
)

/** The hook output when the worker has nothing to report or couldn't read the event. */
const val NOTHING = "{}"
