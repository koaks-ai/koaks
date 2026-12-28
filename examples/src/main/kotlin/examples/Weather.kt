package examples

import kotlinx.coroutines.future.await
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

internal suspend fun currentWeather(latitude: Double, longitude: Double): String? {
    val url = "https://api.open-meteo.com/v1/forecast?latitude=$latitude&longitude=$longitude" +
        "&current=temperature_2m,precipitation,wind_speed_10m&timezone=auto"
    val request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).build()
    return try {
        HttpClient.newHttpClient().use { http ->
            val response = http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).await()
            response.body().takeIf { response.statusCode() == 200 }
        }
    } catch (_: IOException) {
        null
    }
}
