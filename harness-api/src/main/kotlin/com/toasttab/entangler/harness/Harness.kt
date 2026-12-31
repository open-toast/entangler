/*
 * Copyright (c) 2026 Toast, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.toasttab.entangler.harness

import java.nio.file.Path

/**
 * Returns the session name used to handle and log events without a session ID. Each combination of [harness] and working
 * directory [cwd] gets its own session.
 */
fun unnamedSession(harness: String, cwd: Path?): String =
    "unnamed $harness session in ${cwd ?: "no directory"}"

/**
 * An adapter that parses hook events, formats replies and configures the harness to reach the worker. Register the
 * implementation in `META-INF/services` so `ServiceLoader` can find it.
 */
interface Harness {
    /** The harness name used by the launcher's `hook` command, HTTP path and event log. */
    val name: String

    /** The harness name shown to the user. */
    val title: String

    /** Installation settings that connect the harness to the worker. */
    val setup: Setup

    /**
     * Whether the agent reads hook output before a tool call. If it doesn't, the worker saves its response for the next
     * reply the agent reads.
     */
    val hearsBeforeTools: Boolean
        get() = true

    /** Returns the event described by the hook payload, or null if the worker ignores it. */
    fun event(payload: HookPayload): Event?

    /** Formats [answer] as hook output for [event]. */
    fun reply(event: Event, answer: Answer): String
}

/** The point in a session when a hook fires. Its [label] identifies it in the event log and statistics. */
enum class Moment(
    val label: String
) {
    /** The start of a session. */
    SESSION_START("SessionStart"),

    /** The moment the user sends the agent a prompt. */
    PROMPT("UserPromptSubmit"),

    /** The moment before the agent calls a tool. */
    BEFORE_TOOL("PreToolUse"),

    /** The moment after a tool call returns. */
    AFTER_TOOL("PostToolUse"),

    /** The agent's request to end its turn. */
    STOP("Stop"),

    /** A subagent's request to stop. */
    SUBAGENT_STOP("SubagentStop"),
}

/**
 * A harness event in the worker's format.
 *
 * @property harness the harness that reported the event
 * @property moment the point in the session when the hook fired
 * @property session the session ID assigned by the harness
 * @param agent the subagent making the tool call or ending its work, or null for the session's own agent
 * @property cwd the working directory of the session or tool call, or null if the harness omits it
 * @param tool the harness's name for the tool, used in the event log
 * @param command the shell command the tool runs, or null if it runs none
 * @param edited absolute paths of the files the tool writes
 * @param read absolute path of the file the tool reads
 * @param held whether the worker has already blocked this turn or subagent from ending once
 * @param running the subagents the harness reports as running in the background, or null if it omits that information
 * @param listed all background tasks listed by the harness, each with its type, status and ID for the event log
 * @param output the tool's original output when the harness replaces it with the hook's reply
 * @param mark an ID that distinguishes events at the same point in a session so the worker can detect duplicate hook calls,
 *     or null if the harness omits it
 * @param proposed the file contents after a successful edit, predicted from the current contents, or null if the result can't
 *     be predicted before the call
 */
class Event(
    val harness: Harness,
    val moment: Moment,
    val session: String,
    val agent: String?,
    val cwd: Path?,
    val tool: String?,
    val command: String?,
    val edited: List<Path>,
    val read: Path?,
    val held: Boolean,
    val running: Set<String>?,
    val listed: List<String>,
    val output: String? = null,
    val mark: String? = null,
    val proposed: (current: String?) -> String?,
)

/**
 * The worker's response to an event. If all fields are unset, the worker sends no message.
 *
 * @param advice a message for the agent
 * @param hold the reason the turn or subagent can't end yet
 * @param notice a line shown only to the user
 */
data class Answer(
    val advice: String? = null,
    val hold: String? = null,
    val notice: String? = null
)

/**
 * Installation settings for connecting a harness to the worker through JSON hook handlers or a file that entangler owns and
 * the harness loads.
 *
 * @param directory the name of the settings directory under the user's home directory. An installation may append a suffix to
 *     this name.
 * @param file the path to the hooks file relative to the settings directory
 * @param owned whether entangler owns [file] and should delete it when it's empty
 * @param hooks the handlers to install. When [layout] is [Layout.WHOLE], these describe the hooks implemented by [content] and
 *     aren't written separately.
 * @param server the MCP server entry that registers the worker when the harness's hooks call its MCP tool
 * @param changed the message to display after changing the hooks
 * @param content the contents of [file] when [layout] is [Layout.WHOLE]. The first line must be a comment identifying
 *     entangler as the owner and must stay the same across versions.
 */
class Setup(
    val directory: String,
    val file: String,
    val owned: Boolean,
    val hooks: List<Hook>,
    val server: Server?,
    val changed: String,
    val layout: Layout = Layout.BY_EVENT,
    val content: String? = null,
) {
    /**
     * The environment variables the harness passes to its hooks. When any of these variables is set, the launcher skips hooks
     * for other harnesses.
     */
    val given: Set<String> = hooks.mapNotNullTo(sortedSetOf()) { (it.handler as? Command)?.directory }

    /** Whether the harness reports every tool call without filtering by tool name. */
    val tellsEveryCall = hooks.any { it.moment == Moment.AFTER_TOOL && it.matcher == null }
}

/** The format the harness uses to store hooks in its settings file. */
enum class Layout {
    /** Claude Code's settings layout. Under `hooks`, each event maps to groups of handlers, each with a matcher. */
    BY_EVENT,

    /**
     * Antigravity's hooks file layout. Each top-level key names a set of hooks. Within a set, tool call events map to
     * groups of handlers, each with a matcher. Other events map directly to handlers.
     */
    BY_NAME,

    /**
     * Keep the first line of [Setup.content] stable. Changing it makes entangler treat files it installed earlier as someone
     * else's.
     */
    WHOLE,
}

/**
 * A hook that calls the worker through [handler] at [moment] for tools matching [matcher], or for all tools if the
 * matcher is null.
 *
 * @param event the harness's name for the event at that moment
 */
class Hook(
    val moment: Moment,
    val matcher: String?,
    val handler: Handler,
    val event: String = moment.label,
)

/** The way a hook contacts the worker and how many seconds the harness waits for a response. */
sealed interface Handler {
    /** The hook timeout in seconds. */
    val timeout: Int
}

/**
 * A hook handler that runs the launcher. The launcher starts the worker if it isn't running.
 *
 * @property directory the name of the environment variable containing the session's directory, or null to use the hook's
 *     working directory
 */
class Command(
    override val timeout: Int,
    val directory: String? = null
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

/** The TOML [entry] that registers the worker as an MCP server in the [file] beside the hooks. */
class Server(
    val file: String,
    val entry: String
)

/** The hook output when the worker has nothing to report or couldn't read the event. */
const val NOTHING = "{}"
