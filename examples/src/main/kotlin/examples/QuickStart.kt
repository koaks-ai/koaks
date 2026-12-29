package examples

import kotlinx.serialization.Serializable
import org.koaks.ai.providers.OpenAI
import org.koaks.core.agent
import org.koaks.core.stream
import java.io.File
import java.util.Properties

// 可以直接填写这三项。API_KEY 留空时沿用 examples/local.properties。
private const val API_KEY = ""
private const val BASE_URL = "https://api.deepseek.com/v1"
private const val MODEL_ID = "deepseek-flash"

@Serializable
private data class Coordinates(val latitude: Double, val longitude: Double)

suspend fun main() {
    OpenAI(apiKey, baseUrl, providerId = providerId).use { client ->
        val assistant = agent {
            id = "weather"
            model = client.responses(modelId)
            instructions = "先调用 get_weather 查询天气，再用一句中文回答，并注明数据来自 Open-Meteo。"
            tools {
                tool<Coordinates>("get_weather", "根据经纬度查询当前气温、降水量和风速") { (lat, lon) ->
                    progress("正在查询天气（$lat, $lon）")
                    currentWeather(lat, lon) ?: fail("天气服务暂时不可用")
                }
            }
        }

        assistant.use {
            val printer = AgentEventPrinter()
            assistant.stream("杭州现在天气怎么样？").collect { event -> printer.print(event) }
        }
    }
}

private val local = Properties().apply {
    if (API_KEY.isBlank()) {
        val file = if (File("examples").isDirectory) File("examples/local.properties") else File("local.properties")
        require(file.isFile) { "请在 QuickStart.kt 中填写 API_KEY，或配置 examples/local.properties" }
        file.reader().use { load(it) }
    }
}

internal val apiKey = local.getProperty("responses.apiKey", API_KEY).ifBlank { null }
internal val baseUrl = local.getProperty("responses.baseUrl", BASE_URL)
internal val modelId = local.getProperty("responses.model", MODEL_ID)
internal val providerId = local.getProperty("responses.providerId", "demo")
