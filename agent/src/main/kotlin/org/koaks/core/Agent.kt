package org.koaks.core

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.last
import org.koaks.ai.UserMessage
import org.koaks.framework.AgentEvent
import org.koaks.framework.AgentLoop
import org.koaks.framework.ExecutionEnd
import org.koaks.framework.ExecutionResult
import org.koaks.runtime.AgentRuntime
import org.koaks.runtime.SessionOwner

/**
 * A reusable agent definition. Each execution gets its own context and event sequence.
 *
 * Supply application data of type [C] with each call. Pass a session ID to reuse history
 * for the owner selected by [AgentScope.sessionScope]. Omit it for an isolated request.
 * Closing the agent prevents new executions and leaves caller-supplied resources open.
 */
interface Agent<C : Any> : AutoCloseable {
    /**
     * Executes [input] once with the caller's [external] data and returns the final outcome.
     * Use [stream] when the caller also needs progress events.
     *
     * @throws IllegalArgumentException if [sessionId] is blank or supplied without a session scope.
     * @throws IllegalStateException if the agent is closed.
     */
    suspend fun run(input: String, external: C, sessionId: String? = null): ExecutionResult =
        run(UserMessage(input), external, sessionId)

    suspend fun run(input: UserMessage, external: C, sessionId: String? = null): ExecutionResult =
        (stream(input, external, sessionId).last().payload as ExecutionEnd).result

    /**
     * Returns a cold flow. Each collection starts a separate execution, even for the same [sessionId].
     * Read the result from [ExecutionEnd] in that collection to avoid repeating the request.
     * Session validation happens on collection. Cancellation and collector failures propagate
     * to the caller and can prevent delivery of the final event.
     */
    fun stream(input: String, external: C, sessionId: String? = null): Flow<AgentEvent> =
        stream(UserMessage(input), external, sessionId)

    fun stream(input: UserMessage, external: C, sessionId: String? = null): Flow<AgentEvent>
}

/** Runs an agent that requires no application data. */
suspend fun Agent<Unit>.run(input: String, sessionId: String? = null): ExecutionResult =
    run(input, Unit, sessionId)

/** Starts a new execution on each collection, supplying [Unit] as the application context. */
fun Agent<Unit>.stream(input: String, sessionId: String? = null): Flow<AgentEvent> =
    stream(input, Unit, sessionId)

suspend fun Agent<Unit>.run(input: UserMessage, sessionId: String? = null): ExecutionResult =
    run(input, Unit, sessionId)

fun Agent<Unit>.stream(input: UserMessage, sessionId: String? = null): Flow<AgentEvent> =
    stream(input, Unit, sessionId)

internal class DefaultAgent<C : Any>(
    private val loop: AgentLoop<C>,
    private val runtime: AgentRuntime,
    private val sessionScope: ((C) -> SessionOwner)?,
) : Agent<C> {
    override fun stream(input: UserMessage, external: C, sessionId: String?): Flow<AgentEvent> =
        runtime.stream(loop, input, external, sessionId, sessionScope)

    override fun close() = loop.close()
}
