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

package com.toasttab.entangler.log

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * A log entry for one hook event and how the worker handled it. It includes file paths and analyzer results but never file
 * contents.
 *
 * @property at time the worker handled the event, in milliseconds since the epoch
 * @property session ID of the session that produced the event
 * @property harness name of the harness that sent the event
 * @property event event name, such as `PostToolUse`
 * @property agent subagent that produced the event, or null for the session's main agent
 * @property tool harness name for the tool, or null if the event isn't a tool call
 * @property micros time spent handling the event, in microseconds
 * @property pending number of analyses still running or pending when the reply was due
 * @property withheld number of findings omitted because the worker couldn't trust the analyzer's results
 * @property later number of findings that didn't fit in the reply
 * @property blocked whether the reply prevented a turn or subagent from ending
 * @property unresolved number of findings introduced by the session that remained at the end of the turn
 * @property resolved number of previously reported findings that were gone by the end of the turn
 * @property unanalyzed number of files in the session for which an analyzer had no result at the end of the turn
 * @property unread number of checkouts the worker hadn't finished reading when the wait at the end of the turn expired
 * @property replanned number of files in the session for which the worker planned analysis again at the end of the turn
 * @property unfinished number of files the worker let through at the end of the turn with planning or analysis still pending
 *     because it had flagged them at the end of an earlier turn
 * @property steps time spent on each step at the end of the turn
 * @property listed background tasks the harness listed, each with its type, status and ID
 * @property released subagents the worker considered stopped at the end of the turn
 * @property tasks results for the Gradle tasks requested by a shell command
 * @property unchecked rules the reply identified as ones an analyzer can't check
 * @property heard whether the worker handled the event in time for the agent to see the reply and the harness shows hook
 *     replies for this event
 * @property held whether the harness reported that a hook had already blocked the turn or subagent from ending. The worker
 *     won't block it again.
 * @property unsent whether the reply was ready only after the harness stopped waiting for the hook. The agent never saw a
 *     late reply, so its findings don't count as reported.
 * @property carried types of lines that would have blocked a turn or subagent from ending a second time. The worker saves
 *     them for the next reply the main agent sees.
 * @property hold line types in a blocking reply, in the order the lines appeared
 * @property notices message types in a nonblocking reply, in the order the messages appeared
 * @property analyses analyses used to prepare the reply
 * @property told findings the reply reported to the agent for the first time
 * @property shown findings listed in a blocking reply, including any reported earlier. These include findings attributed to
 *     the session and those whose origin is unknown.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class LoggedEvent(
    @EncodeDefault val at: Long = 0,
    @EncodeDefault val session: String = "",
    @EncodeDefault val harness: String = "",
    @EncodeDefault val event: String = "",
    val agent: String? = null,
    @EncodeDefault val tool: String? = null,
    @EncodeDefault val micros: Long = 0,
    @EncodeDefault val pending: Int = 0,
    @EncodeDefault val withheld: Int = 0,
    @EncodeDefault val later: Int = 0,
    @EncodeDefault val blocked: Boolean = false,
    val unresolved: Int? = null,
    val resolved: Int? = null,
    val unanalyzed: Int? = null,
    val unread: Int? = null,
    val replanned: Int? = null,
    val unfinished: Int? = null,
    val steps: StopSteps? = null,
    val listed: List<String>? = null,
    val released: List<String>? = null,
    val tasks: TasksAsked? = null,
    val unchecked: List<String>? = null,
    val heard: Boolean? = null,
    val held: Boolean? = null,
    val unsent: Boolean? = null,
    val carried: List<String>? = null,
    val hold: List<String>? = null,
    val notices: List<String>? = null,
    @EncodeDefault val analyses: List<LoggedAnalysis> = emptyList(),
    @EncodeDefault val told: List<ToldFinding> = emptyList(),
    val shown: List<ToldFinding>? = null,
) {
    /** Serializes the event as a log line without a line ending. */
    fun line(): String =
        FORMAT.encodeToString(this)

    companion object {
        /** Parses an event from [line], or returns null if the line doesn't contain an event. */
        fun read(line: String): LoggedEvent? =
            try {
                FORMAT.decodeFromString<LoggedEvent>(line)
            } catch (_: SerializationException) {
                null
            }
    }
}

/**
 * One analyzer's result for a single file.
 *
 * @property file the path to the file
 * @property analyzer the analyzer's ID
 * @property outcome how the analysis ended
 * @property micros analysis time in microseconds
 * @property cached whether the worker already had the result cached
 * @property findings the number of findings the analyzer reported
 * @property note the start of the analyzer's error message, or null if there was no error
 * @property against what the analyzer compiled the file against if it couldn't resolve the file's types, or null
 *     otherwise
 * @property retries the number of times the worker automatically replanned the file before this analysis because a
 *     build was rewriting its classes, or null if it never retried
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class LoggedAnalysis(
    @EncodeDefault val file: String = "",
    @EncodeDefault val analyzer: String = "",
    @EncodeDefault val outcome: String = "",
    @EncodeDefault val micros: Long = 0,
    @EncodeDefault val cached: Boolean = false,
    @EncodeDefault val findings: Int = 0,
    @EncodeDefault val note: String? = null,
    val against: String? = null,
    val retries: Int? = null,
)

/** A finding reported to the agent, with its [file], [line], [rule] and [analyzer]. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class ToldFinding(
    @EncodeDefault val file: String = "",
    @EncodeDefault val analyzer: String = "",
    @EncodeDefault val rule: String = "",
    @EncodeDefault val line: Int = 0,
)

/**
 * Time spent on each step at the end of a turn, in microseconds, and the number of files covered.
 *
 * @property scans time spent waiting for scans of the session's checkouts
 * @property wiring time spent reading build wiring for checkouts where the session changed a file
 * @property planning time spent waiting for plans for the session's files
 * @property sync time spent waiting for syncs
 * @property gather time spent waiting for analyses and collecting findings
 * @property files number of session files covered by the end-of-turn response
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class StopSteps(
    @EncodeDefault val scans: Long = 0,
    @EncodeDefault val wiring: Long = 0,
    @EncodeDefault val planning: Long = 0,
    @EncodeDefault val sync: Long = 0,
    @EncodeDefault val gather: Long = 0,
    @EncodeDefault val files: Int = 0,
)

/**
 * Results for the Gradle tasks requested by a shell command.
 *
 * @property asked space-separated names of requested tasks that duplicate analyzer checks
 * @property verdict the result the analyzers returned in place of those tasks
 * @property about space-separated names of the tasks the verdict covers
 * @property files the number of source files changed on the branch
 * @property findings the number of findings introduced on the branch
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class TasksAsked(
    @EncodeDefault val asked: String = "",
    @EncodeDefault val verdict: String = "",
    @EncodeDefault val about: String = "",
    @EncodeDefault val files: Int = 0,
    @EncodeDefault val findings: Int = 0,
)

private val FORMAT =
    Json {
        ignoreUnknownKeys = true
    }
