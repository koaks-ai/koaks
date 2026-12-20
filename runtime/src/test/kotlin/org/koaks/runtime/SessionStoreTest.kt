package org.koaks.runtime

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.koaks.ai.AssistantMessage
import org.koaks.ai.UserMessage
import org.koaks.framework.TurnOutput
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class SessionStoreTest {
    private val key = SessionKey(SessionOwner("tenant", "user"), "agent", "chat")

    @Test
    fun concurrentWritersCannotBothCommitToTheSameVersion() = runBlocking<Unit> {
        val store = InMemorySessionStore()
        val turn = CommittedTurn("r1", 1, UserMessage("input"), TurnOutput(AssistantMessage("answer")))
        val results = List(2) { index ->
            async(Dispatchers.Default) { store.append(key, 0, turn.copy(executionId = "execution-$index")) }
        }.awaitAll()

        assertEquals(setOf(CommitResult.Committed(1), CommitResult.Conflict), results.toSet())
        val original = assertNotNull(store.load(key))
        assertEquals(1L, original.version)
        assertEquals(CommitResult.Committed(2), store.append(key, original.version, turn))
        assertEquals(1, original.turns.size)
        assertEquals(2, store.load(key)?.turns?.size)
    }
}
