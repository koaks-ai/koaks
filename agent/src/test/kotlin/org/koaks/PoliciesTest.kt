package org.koaks

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PoliciesTest {
    private val call = ToolCallBlock("a", "lookup")
    private val owner = SessionOwner("acme", "bob")

    @Test
    fun perTurnEffortResetsAndKeepsTheOutputCap() = runBlocking<Unit> {
        val llm = Script(listOf(calls(call), answer(), answer()))
        val assistant = agent {
            model = llm
            reasoningEffort = ReasoningEffort.Medium
            tools { tool("lookup", "read") { "found" } }
            hooks {
                onModel {
                    before {
                        it.limitOutputTokens(64)
                        if (it.context.execution.turn == 2) it.reasoningEffort = ReasoningEffort.XHigh
                    }
                }
            }
        }
        assertIs<ExecutionResult.Completed>(assistant.run("first"))
        assertIs<ExecutionResult.Completed>(assistant.run("second"))
        assertEquals(
            listOf(ReasoningEffort.Medium, ReasoningEffort.XHigh, ReasoningEffort.Medium),
            llm.requests.map { it.reasoningEffort },
        )
        assertTrue(llm.requests.all { it.maxOutputTokens == 64 })
    }

    @Test
    fun concurrentExecutionsHaveIndependentToolContextsAndInstructions() = runBlocking<Unit> {
        val llm = Script(listOf(calls(call), calls(call), answer("second"), answer("first")))
        val waiting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val assistant = agent<String> {
            id = "editor"
            model = llm
            instructions { dynamic { context.external } }
            sessionScope { SessionOwner(it, "user") }
            tools {
                tool("lookup", "lookup") {
                    if (context.external == "one") {
                        waiting.complete(Unit)
                        release.await()
                    }
                    context.external
                }
            }
        }
        withTimeout(5_000) {
            val first = async { assistant.run("first", "one", "chat") }
            waiting.await()
            assertIs<ExecutionResult.Completed>(assistant.run("second", "two", "chat"))
            release.complete(Unit)
            assertIs<ExecutionResult.Completed>(first.await())
        }
        assertEquals(listOf("one", "two", "two", "one"), llm.requests.map { it.instructions })
        val results = llm.requests.drop(2).map { assertIs<ToolResultBlock>(it.messages.last()).text }
        assertEquals(listOf("two", "one"), results)
    }

    @Test
    fun lastAllowedTurnCommitsThenStopsWithoutAnExtraModelCall() = runBlocking<Unit> {
        val llm = Script(listOf(calls(call, usage = null)))
        val store = InMemorySessionStore()
        val assistant = agent(AgentRuntime(store)) {
            id = "editor"
            sessionScope { owner }
            model = llm
            tools { tool("lookup", "read") { "found" } }
            limits { maxTurns = 1 }
        }
        val events = assistant.stream("hello", "chat").toList()
        val result = assertIs<ExecutionResult.Stopped>(events.result())
        assertEquals("turn_limit", result.reason)
        assertEquals(1, result.completedTurns)
        assertNull(result.usage)
        assertFalse(result.usageComplete)
        assertEquals(1, events.count { it.payload == TurnStart })
        assertEquals(1, llm.requests.size)
        val turn = store.load(SessionKey(owner, "editor", "chat"))!!.turns.single()
        assertEquals("found", turn.output.toolResults.single().text)
    }

    @Test
    fun tokenBudgetUsesTheFullRequestAndPerTurnUsage() = runBlocking<Unit> {
        val llm = Script(listOf(calls(call), calls(call)))
        val seen = mutableListOf<ModelRequest>()
        val assistant = agent {
            model = llm
            limits {
                maxTotalTokens = 11
                estimateInputTokens = { seen += it; 2L }
            }
            tools { tool("lookup", "read") { "found" } }
            hooks {
                onModel {
                    before {
                        it.limitOutputTokens(7)
                        it.limitOutputTokens(90)
                    }
                }
            }
        }
        val result = assertIs<ExecutionResult.Stopped>(assistant.run("hello"))
        assertEquals("token_limit", result.reason)
        assertEquals(Usage(4, 6), result.usage)
        assertTrue(result.usageComplete)
        assertEquals(2, result.completedTurns)
        assertEquals(listOf<Int?>(7, 4), llm.requests.map { it.maxOutputTokens })
        assertEquals(listOf(1, 3, 5), seen.map { it.messages.size })
        assertTrue(seen.all { it.tools.single().name == "lookup" })
    }

    @Test
    fun cachedAndReasoningTokensAreAlreadyInTheBudgetTotals() = runBlocking<Unit> {
        val llm = Script(listOf(calls(call, usage = Usage(30, 10, 20, 0, 4)), answer()))
        val assistant = agent {
            model = llm
            limits {
                strict = true
                maxTotalTokens = 100
                estimateInputTokens = { 15 }
            }
            tools { tool("lookup", "read") { "found" } }
        }
        val result = assertIs<ExecutionResult.Completed>(assistant.run("hello"))
        assertEquals(45, llm.requests.last().maxOutputTokens)
        assertEquals(Usage(35, 17), result.usage)
        assertTrue(result.usageComplete)
    }

    @Test
    fun missingUsageStaysUnknownAcrossTurns() = runBlocking<Unit> {
        for (strictMode in listOf(true, false)) {
            val llm = Script(listOf(calls(call, usage = null), answer()))
            val assistant = agent {
                model = llm
                tools { tool("lookup", "read") { "found" } }
                limits {
                    strict = strictMode
                    maxTotalTokens = 100
                    estimateInputTokens = { 1L }
                }
            }
            val result = assistant.run("hello")
            assertFalse(result.usageComplete)
            if (strictMode) {
                assertEquals("usage_unknown", assertIs<ExecutionResult.Stopped>(result).reason)
                assertEquals(1, llm.requests.size)
            } else {
                assertIs<ExecutionResult.Completed>(result)
                assertEquals(Usage(5, 7), result.usage)
            }
        }
    }

    @Test
    fun instructionsResolveOnceAndTemporaryContextDoesNotEnterHistory() = runBlocking<Unit> {
        val llm = Script(listOf(answer("old"), calls(call), answer("saved"), answer("ok")))
        val snapshots = mutableListOf<ExecutionContext>()
        val dynamic = mutableListOf<String>()
        val assistant = agent<String> {
            model = llm
            id = "editor"
            sessionScope { owner }
            instructions {
                +"base"
                dynamic {
                    dynamic += context.external
                    context.external
                }
            }
            hooks {
                onTurn {
                    before { turn ->
                        turn.addContext(listOf("retrieved ${turn.context.execution.turn}"))
                        if (turn.context.execution.turn == 1) {
                            turn.bindTool(ToolDefinition<String, String>(ToolSchema("lookup", "temporary"), { it }) {
                                snapshots += context.execution
                                context.external
                            })
                        }
                    }
                }
            }
        }
        assistant.run("old", "fr", "s")
        val events = assistant.stream("new", "en", "s").toList()
        val injections = listOf(ContextInjected("instructions", 2), ContextInjected("hook", 1))
        assertEquals(injections + injections, events.map { it.payload }.filterIsInstance<ContextInjected>())
        assertFalse(events.toString().contains("retrieved"))
        assistant.run("follow up", "zh", "s")
        assertEquals(listOf("fr", "en", "zh"), dynamic)
        assertEquals(listOf("base\nfr\nretrieved 1", "base\nen\nretrieved 1",
            "base\nen\nretrieved 2", "base\nzh\nretrieved 1"), llm.requests.map { it.instructions })
        assertEquals(listOf(1, 1, 0, 1), llm.requests.map { it.tools.size })
        assertEquals(3, snapshots.single().messages.size)
        assertEquals(llm.requests[1], snapshots.single().request)
        val messages = llm.requests.last().messages
        assertEquals(7, messages.size)
        assertEquals(UserMessage("old"), messages[0])
        assertEquals("old", assertIs<AssistantMessage>(messages[1]).text)
        assertEquals(UserMessage("new"), messages[2])
        assertEquals(call, assertIs<AssistantMessage>(messages[3]).blocks.single())
        assertEquals(ToolResultBlock("a", "en"), messages[4])
        assertEquals("saved", assertIs<AssistantMessage>(messages[5]).text)
        assertEquals(UserMessage("follow up"), messages[6])
    }

    @Test
    fun onlyTheEffectiveContextOfAnAdmittedTurnIsReported() = runBlocking<Unit> {
        val llm = Script(listOf(answer(), answer(), answer()))
        val assistant = agent {
            id = "context"
            sessionScope { owner }
            model = llm
            hooks {
                onTurn {
                    before {
                        it.addContext("  ")
                        it.addContext(listOf("private A", "", "private B"), "search", estimatedTokens = 8)
                        if (it.context.execution.messages.size >= 5) {
                            it.dropHistory(4, "window")
                            it.dropHistory(2, "weaker")
                        }
                    }
                }
                onModel { before { if (it.context.execution.input == "skip") it.stop("budget") } }
            }
        }
        assistant.run("first", "chat")
        assistant.run("second", "chat")
        val events = assistant.stream("third", "chat").toList()
        assertEquals(listOf(
            TurnStart, ContextInjected("search", 2, 8), ContextTrimmed(4, 1, "window"),
            ModelStart("test", "script"),
        ), events.drop(1).take(4).map { it.payload })
        assertEquals(listOf(UserMessage("third")), llm.requests.last().messages)
        assertEquals("private A\nprivate B", llm.requests.last().instructions)
        assertFalse(events.toString().contains("private"))

        val stopped = assistant.stream("skip", "chat").toList()
        assertEquals(listOf(ExecutionStart, ExecutionEnd(stopped.result())), stopped.map { it.payload })
        assertEquals("budget", assertIs<ExecutionResult.Stopped>(stopped.result()).reason)
        assertEquals(3, llm.requests.size)
    }

    @Test
    fun recoverableToolErrorsAndUnknownWritesHaveDifferentOutcomes() = runBlocking<Unit> {
        val llm = Script(listOf(calls(call), calls(call), answer()))
        val store = InMemorySessionStore()
        var writes = 0
        val assistant = agent(AgentRuntime(store)) {
            model = llm
            id = "editor"
            sessionScope { owner }
            tools {
                tool("lookup", "read") {
                    if (++writes == 1) fail("unavailable")
                    error("private exception")
                }
            }
        }
        val events = assistant.stream("hello", "chat").toList()
        val failed = assertIs<ExecutionResult.Failed>(events.result())
        assertEquals("tool_outcome_unknown", failed.reason)
        assertEquals("a", failed.unknownCallId)
        assertEquals(1, failed.completedTurns)
        assertEquals(Usage(4, 6), failed.usage)
        assertEquals(listOf(ToolStatus.Failed, ToolStatus.Unknown),
            events.mapNotNull { (it.payload as? ToolEnd)?.status })
        assertFalse(events.toString().contains("private exception"))
        assertEquals(2, writes)
        assertIs<ExecutionResult.Completed>(assistant.run("continue", "chat"))
        assertEquals(2, writes)
        val previous = llm.requests.last().messages
        assertEquals(ToolResultBlock("a", "unavailable", true), previous[2])
        assertEquals(UserMessage("continue"), previous[3])
    }

    @Test
    fun duplicateDeclarationsFailBeforeModelIo() {
        val llm = Script(emptyList())
        assertFailsWith<IllegalArgumentException> {
            agent {
                model = llm
                tools { tool("lookup", "first") { "x" } }
                tools { tool("lookup", "second") { "y" } }
            }
        }
        assertFailsWith<IllegalArgumentException> {
            agent {
                model = llm
                instructions = "one"
                instructions { +"two" }
            }
        }
        assertTrue(llm.requests.isEmpty())
    }
}
