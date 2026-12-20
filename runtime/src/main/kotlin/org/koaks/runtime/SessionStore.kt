package org.koaks.runtime

import org.koaks.ai.UserMessage
import org.koaks.framework.TurnOutput
import java.util.concurrent.ConcurrentHashMap

/** Tenant and user identity supplied by the application for session isolation. */
data class SessionOwner(val tenantId: String, val userId: String) {
    init { require(tenantId.isNotBlank() && userId.isNotBlank()) }
}

/** Use all three components for storage and coordination. Session IDs can repeat across owners and agents. */
data class SessionKey(val owner: SessionOwner, val agentId: String, val sessionId: String) {
    init { require(agentId.isNotBlank() && sessionId.isNotBlank()) }
}

/**
 * One complete turn to append atomically. The pair [executionId] and [turn] identifies
 * the turn within its session. Only the first turn of an execution includes [input].
 */
data class CommittedTurn(
    val executionId: String,
    val turn: Int,
    val input: UserMessage?,
    val output: TurnOutput,
)

/** Session history in commit order. Later writes leave previously loaded snapshots unchanged. */
class SessionState(val version: Long, turns: List<CommittedTurn>) {
    val turns: List<CommittedTurn> = java.util.List.copyOf(turns)
}

/** A confirmed write supplies the next expected version. A conflict leaves history unchanged. */
sealed interface CommitResult {
    data class Committed(val newVersion: Long) : CommitResult
    data object Conflict : CommitResult
}

/** Versioned storage for conversation history. Implementations may serve concurrent runtimes. */
interface SessionStore {
    /** Returns a snapshot for [key], or null when the session has no committed history. */
    suspend fun load(key: SessionKey): SessionState?

    /**
     * Atomically compare [expectedVersion], append [turn], and advance the session version.
     * Treat a missing session as version zero. Return [CommitResult.Conflict] on a version
     * mismatch. If the write outcome cannot be determined, propagate the storage exception.
     */
    suspend fun append(key: SessionKey, expectedVersion: Long, turn: CommittedTurn): CommitResult
}

/** Keeps history in memory for the lifetime of this store instance. */
class InMemorySessionStore : SessionStore {
    private val sessions = ConcurrentHashMap<SessionKey, SessionState>()

    override suspend fun load(key: SessionKey): SessionState? = sessions[key]

    override suspend fun append(key: SessionKey, expectedVersion: Long, turn: CommittedTurn): CommitResult {
        var result: CommitResult = CommitResult.Conflict
        // Compare and replace under the same per-key operation so only one writer wins a version.
        sessions.compute(key) { _, previous ->
            if ((previous?.version ?: 0L) != expectedVersion) return@compute previous

            val next = SessionState(expectedVersion + 1, previous?.turns.orEmpty() + turn)
            result = CommitResult.Committed(next.version)
            next
        }
        return result
    }
}
