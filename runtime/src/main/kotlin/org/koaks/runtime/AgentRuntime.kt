package org.koaks.runtime

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.koaks.ai.UserMessage
import org.koaks.common.id.IdGenerator
import org.koaks.framework.AgentEvent
import org.koaks.framework.AgentLoop
import org.koaks.framework.CommitStatus
import org.koaks.framework.ExecutionEnd
import org.koaks.framework.ExecutionRef
import org.koaks.framework.ExecutionResult
import org.koaks.framework.ExecutionStart
import java.util.concurrent.ConcurrentHashMap

/**
 * Coordinates executions and session access across agents that share this runtime.
 * The active-session check is local to this instance. The store's version check protects
 * against conflicting writes from other runtimes.
 */
class AgentRuntime(private val store: SessionStore = InMemorySessionStore()) {
    private val active = ConcurrentHashMap.newKeySet<SessionKey>()

    /**
     * Creates a cold flow. Each collection allocates a fresh execution ID and sequence.
     * When [sessionId] is present, [sessionScope] selects the owner from [external].
     * An occupied session produces a `session_busy` failure without entering [loop].
     * Omitting [sessionId] bypasses session storage.
     */
    fun <C : Any> stream(
        loop: AgentLoop<C>,
        input: String,
        external: C,
        sessionId: String?,
        sessionScope: ((C) -> SessionOwner)?,
    ): Flow<AgentEvent> = stream(loop, UserMessage(input), external, sessionId, sessionScope)

    fun <C : Any> stream(
        loop: AgentLoop<C>,
        input: UserMessage,
        external: C,
        sessionId: String?,
        sessionScope: ((C) -> SessionOwner)?,
    ): Flow<AgentEvent> = flow {
        val key = sessionId?.let {
            val owner = requireNotNull(sessionScope) { "A session requires a sessionScope" }(external)
            SessionKey(owner, loop.agent.id, it)
        }
        val ref = ExecutionRef(loop.agent.id, IdGenerator.nextId(), sessionId)
        var seq = 0L
        emit(AgentEvent(ref, ++seq, null, ExecutionStart))

        // A rejected execution must exit before the finally block that releases the owner's key.
        if (key != null && !active.add(key)) {
            val failure = ExecutionResult.Failed(ref.executionId, "session_busy")
            emit(AgentEvent(ref, ++seq, null, ExecutionEnd(failure)))
            return@flow
        }

        var version = 0L
        val result = try {
            loop.execute(
                ref, input, external,
                history = {
                    val state = key?.let { store.load(it) }
                    version = state?.version ?: 0L
                    state?.turns.orEmpty().flatMap { listOfNotNull(it.input) + it.output.messages }
                },
                commit = { number, output ->
                    if (key == null) {
                        CommitStatus.NotRequired
                    } else {
                        // Store the user's input once so reloading history cannot duplicate it across turns.
                        val user = if (number == 1) input else null
                        val turn = CommittedTurn(ref.executionId, number, user, output)
                        when (val saved = store.append(key, version, turn)) {
                            is CommitResult.Committed -> {
                                version = saved.newVersion
                                CommitStatus.Committed
                            }
                            CommitResult.Conflict -> CommitStatus.Conflict
                        }
                    }
                },
                emit = { turn, payload -> emit(AgentEvent(ref, ++seq, turn, payload)) },
            )
        } finally {
            if (key != null) active.remove(key)
        }
        // A collector can start the next request as soon as it receives the terminal event.
        emit(AgentEvent(ref, ++seq, null, ExecutionEnd(result)))
    }
}
