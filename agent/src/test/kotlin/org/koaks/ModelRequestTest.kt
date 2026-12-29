package org.koaks

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.koaks.ai.*
import org.koaks.core.agent
import org.koaks.core.run
import org.koaks.core.stream
import org.koaks.framework.*
import org.koaks.runtime.AgentRuntime
import org.koaks.runtime.InMemorySessionStore
import org.koaks.runtime.SessionKey
import org.koaks.runtime.SessionOwner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ModelRequestTest {
    @Test
    fun pluginReplacementsChainAndStayOutOfHistory() = runBlocking<Unit> {
        val store = InMemorySessionStore()
        val key = SessionKey(SessionOwner("team", "alice"), "editor", "chat")
        val llm = Script(listOf(calls(ToolCallBlock("a", "lookup")), answer(), answer()))
        val submitted = mutableListOf<Message>(UserMessage("temporary"))
        val frozen = mutableListOf<ModelRequest>()
        val injectedTurns = mutableListOf<Int?>()
        val rewrite = Plugin<String> { hooks ->
            hooks.onModel {
                before { call ->
                    val execution = call.context.execution
                    if (execution.input.text == "original" && execution.turn == 1) {
                        call.request = call.request.copy(
                            messages = submitted,
                            instructions = call.context.external,
                            maxOutputTokens = 12,
                        )
                    }
                }
            }
        }
        val assistant = agent(AgentRuntime(store)) {
            id = key.agentId
            sessionScope { key.owner }
            model = llm
            instructions = "base"
            tools { tool("lookup", "read") { "found" } }
            plugin(rewrite) { "temporary instructions" }
            hooks {
                onModel {
                    before { call ->
                        assertNull(call.context.execution.request)
                        if (call.request.instructions != "base") {
                            assertSame(submitted, call.request.messages)
                            assertEquals(12, call.request.maxOutputTokens)
                            call.request = call.request.copy(
                                instructions = "${call.request.instructions} amended",
                                maxOutputTokens = null,
                            )
                        }
                    }
                    after { frozen += checkNotNull(it.context.execution.request) }
                }
            }
        }
        assistant.use {
            it.stream("original", key.sessionId).collect { event ->
                if (event.payload is ContextInjected) injectedTurns += event.turn
            }
            assertIs<ExecutionResult.Completed>(it.run("follow up", key.sessionId))
        }

        assertEquals(3, llm.requests.size)
        assertEquals(listOf<Int?>(2), injectedTurns)
        llm.requests.forEachIndexed { index, request -> assertSame(request, frozen[index]) }
        val first = frozen.first()
        assertEquals("temporary instructions amended", first.instructions)
        assertNull(first.maxOutputTokens)
        assertEquals(listOf<Message>(UserMessage("temporary")), first.messages)
        assertFailsWith<UnsupportedOperationException> { (first.messages as MutableList).clear() }
        for (request in frozen.drop(1)) {
            assertEquals("base", request.instructions)
            assertEquals(UserMessage("original"), request.messages.first())
            assertNull(request.maxOutputTokens)
        }
        val turns = checkNotNull(store.load(key)).turns
        assertEquals(listOf(UserMessage("original"), null, UserMessage("follow up")), turns.map { it.input })
    }

    @Test
    fun splittingAssignmentsAcrossHooksDoesNotChangeTheOutputLimit() = runBlocking<Unit> {
        val sent = mutableListOf<Int?>()
        val llm = eventModel(ModelRef("test", "local", "script"), {
            limits = ModelLimits(maxOutputTokens = 1_024)
        }) { request ->
            sent += request.maxOutputTokens
            ModelFinish(FinishReason.Stop)
        }

        for (split in listOf(false, true)) {
            val assistant = agent<Int> {
                model = llm
                hooks {
                    onModel {
                        before { call ->
                            call.request = call.request.copy(maxOutputTokens = 512)
                            if (!split) call.request = call.request.copy(maxOutputTokens = call.context.external)
                        }
                    }
                    if (split) onModel {
                        before { call ->
                            assertEquals(512, call.request.maxOutputTokens)
                            call.request = call.request.copy(maxOutputTokens = call.context.external)
                        }
                    }
                }
            }
            assistant.use {
                assertIs<ExecutionResult.Completed>(it.run("short", 768))
                assertIs<ExecutionResult.Completed>(it.run("long", 2_048))
            }
        }
        assertEquals(listOf<Int?>(768, 1_024, 768, 1_024), sent)
    }

    @Test
    fun restoringHistoryDoesNotReportAnObsoleteTrim() = runBlocking<Unit> {
        val llm = Script(listOf(answer(), answer()))
        val assistant = agent {
            id = "editor"
            model = llm
            sessionScope { SessionOwner("team", "alice") }
            hooks {
                onTurn {
                    before { if (it.context.execution.messages.size == 3) it.dropHistory(2) }
                }
                onModel {
                    before { call ->
                        assertEquals(1, call.request.messages.size)
                        call.request = call.request.copy(messages = call.context.execution.messages)
                    }
                }
            }
        }
        assistant.use {
            it.run("first", "chat")
            val events = it.stream("second", "chat").toList()
            assertIs<ExecutionResult.Completed>(events.result())
            assertEquals(3, llm.requests.last().messages.size)
            assertTrue(events.none { event -> event.payload is ContextTrimmed })
        }
    }

    @Test
    fun budgetUsesRewrittenMessagesAndInstructionsBeforeAdmittingTheTurn() = runBlocking<Unit> {
        val llm = Script(listOf(answer()))
        val estimates = mutableListOf<Long>()
        val after = mutableListOf<ModelAfter<String>>()
        val assistant = agent<String> {
            model = llm
            limits {
                maxTotalTokens = 10
                estimateInputTokens = { request ->
                    val text = (request.messages.single() as UserMessage).text
                    (text + request.instructions.orEmpty()).length.toLong().also { estimates += it }
                }
            }
            hooks {
                onModel {
                    before { call ->
                        call.request = call.request.copy(messages = listOf(UserMessage(call.context.external)))
                    }
                }
                onModel {
                    before { it.request = it.request.copy(instructions = "abc") }
                    after { after += it }
                }
            }
        }
        assistant.use {
            val events = it.stream("x", "1234567").toList()
            assertEquals("token_limit", assertIs<ExecutionResult.Stopped>(events.result()).reason)
            assertEquals(2, events.size)
            assertEquals(ExecutionStart, events.first().payload)
            assertEquals(HookStatus.Skipped, after.single().status)
            assertNull(after.single().response)
            assertNull(after.single().context.execution.request)
            assertTrue(llm.requests.isEmpty())
            assertIs<ExecutionResult.Completed>(it.run("long original input", "12"))
        }
        assertEquals(listOf(10L, 5L), estimates)
        assertEquals(5, llm.requests.single().maxOutputTokens)
        assertSame(llm.requests.single(), after.last().context.execution.request)
    }
}
