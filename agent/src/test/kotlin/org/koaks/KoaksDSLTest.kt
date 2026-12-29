package org.koaks

import org.koaks.ai.ModelConfig
import org.koaks.common.annotation.KoaksDSL
import org.koaks.core.AgentScope
import org.koaks.core.InstructionContext
import org.koaks.core.InstructionsScope
import org.koaks.core.LimitsScope
import org.koaks.core.ToolScope
import org.koaks.framework.AgentHooks
import org.koaks.framework.CallHooks
import org.koaks.framework.Hooks
import org.koaks.framework.ToolContext
import kotlin.test.Test
import kotlin.test.assertTrue

class KoaksDSLTest {
    @Test
    fun nestedReceiversAcrossModulesShareOneDslMarker() {
        val receivers = listOf(
            AgentScope::class,
            ModelConfig::class,
            InstructionsScope::class,
            InstructionContext::class,
            LimitsScope::class,
            ToolScope::class,
            ToolContext::class,
            Hooks::class,
            AgentHooks::class,
            CallHooks::class,
        )
        for (receiver in receivers) {
            assertTrue(
                receiver.java.isAnnotationPresent(KoaksDSL::class.java),
                "${receiver.simpleName} must use @KoaksDSL",
            )
        }
    }
}
