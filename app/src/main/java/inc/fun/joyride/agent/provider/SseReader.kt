package inc.`fun`.joyride.agent.provider

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.ResponseBody
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader

object SseReader {
    /**
     * Reads Server-Sent Events `data:` JSON objects sequentially from [body].
     * Emits each valid parsed JSONObject immediately as chunks arrive.
     */
    suspend fun readJsonEvents(
        body: ResponseBody,
        url: String,
        knownSecrets: Collection<String>,
        onEvent: suspend (JSONObject) -> Unit
    ) {
        var sawData = false
        val pending = StringBuilder()
        BufferedReader(InputStreamReader(body.byteStream(), Charsets.UTF_8)).use { reader ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val line = reader.readLine() ?: break
                if (line.isEmpty()) {
                    if (pending.isNotEmpty()) {
                        val parsed = runCatching { JSONObject(pending.toString()) }.getOrNull()
                        pending.setLength(0)
                        if (parsed != null) onEvent(parsed)
                    }
                    continue
                }
                if (!line.startsWith("data:")) continue
                val data = line.substring(5).trim()
                if (data.isEmpty()) continue
                sawData = true
                if (data == "[DONE]") break

                if (pending.isNotEmpty()) {
                    pending.append('\n').append(data)
                    val parsed = runCatching { JSONObject(pending.toString()) }.getOrNull()
                    if (parsed != null) {
                        pending.setLength(0)
                        onEvent(parsed)
                    }
                } else {
                    val parsed = runCatching { JSONObject(data) }.getOrNull()
                    if (parsed != null) {
                        onEvent(parsed)
                    } else {
                        pending.append(data)
                    }
                }
            }
            if (pending.isNotEmpty()) {
                val parsed = runCatching { JSONObject(pending.toString()) }.getOrNull()
                if (parsed != null) onEvent(parsed)
            }
        }
        if (!sawData) {
            throw ProviderException(
                rawMessage = "${HttpClients.hostOf(url)} sent no stream events.",
                category = ProviderErrorCategory.SERVER,
                knownSecrets = knownSecrets
            )
        }
    }
}
