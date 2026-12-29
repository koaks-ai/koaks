package examples

import org.koaks.ai.FinishReason
import org.koaks.ai.ModelFinish
import org.koaks.ai.ModelLimits
import org.koaks.ai.ModelRef
import org.koaks.ai.eventModel
import org.koaks.core.agent
import org.koaks.core.run
import org.koaks.framework.ExecutionResult

/** Run with ./gradlew -q :examples:runRequestHooks. Add --args=--truncated to simulate an output limit. */
suspend fun main(args: Array<String>) {
    val truncated = "--truncated" in args
    val assistant = agent {
        id = "request-hooks"
        model = eventModel(ModelRef("local", "demo", "script"), {
            limits = ModelLimits(maxOutputTokens = 16_384)
        }) { request ->
            println("模型收到的输出上限    ${request.maxOutputTokens}")
            ModelFinish(if (truncated) FinishReason.Length else FinishReason.Stop)
        }
        limits {
            maxTotalTokens = 1_100
            estimateInputTokens = { 76L } // Fixed estimate for this offline example.
        }
        hooks {
            onAgent {
                created { println("创建 Agent    ${it.id}") }
                closed { println("关闭 Agent    ${it.id}") }
            }
            onModel {
                before { call ->
                    call.request = call.request.copy(maxOutputTokens = 512)
                }
            }
            onModel {
                before { call ->
                    println("第一个 Hook 的设置    ${call.request.maxOutputTokens}")
                    call.request = call.request.copy(maxOutputTokens = 2_048)
                    println("第二个 Hook 的设置    ${call.request.maxOutputTokens}")
                }
                after { call ->
                    println("模型调用状态    ${call.status} (${call.response?.finish})")
                }
            }
        }
    }
    assistant.use {
        val result = it.run("详细介绍一下杭州。")
        println("执行结果        ${result.javaClass.simpleName}")
        check(if (truncated) result is ExecutionResult.Incomplete else result is ExecutionResult.Completed)
    }
}
