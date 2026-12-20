package inc.`fun`.joyride.agent.provider

import inc.`fun`.joyride.agent.config.SecretRedactor
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

object HttpClients {
    private val remoteClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(120, TimeUnit.SECONDS)
            .build()
    }

    private val localClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(360, TimeUnit.SECONDS)
            .build()
    }

    fun isLoopbackUrl(url: String): Boolean {
        val host = runCatching { URI(url).host?.lowercase()?.trim('[', ']') }.getOrNull() ?: return false
        if (host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "10.0.2.2") {
            return true
        }
        return runCatching { InetAddress.getByName(host).isLoopbackAddress }.getOrDefault(false)
    }

    fun forUrl(url: String): OkHttpClient = if (isLoopbackUrl(url)) localClient else remoteClient

    fun hostOf(url: String): String =
        runCatching { URI(url).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: "server"

    fun parseRetryAfterSeconds(headerValue: String?): Double? {
        val parsed = headerValue?.trim()?.toDoubleOrNull() ?: return null
        return if (parsed >= 0.0 && parsed.isFinite()) parsed else null
    }

    fun extractSafeErrorText(rawBody: String, knownSecrets: Collection<String>, limit: Int = 320): String {
        val trimmed = rawBody.trim()
        var message = trimmed
        runCatching {
            val root = JSONObject(trimmed)
            val errObj: Any? = root.opt("error") ?: root
            val resolved: JSONObject? = when (errObj) {
                is JSONObject -> errObj
                is JSONArray -> (0 until errObj.length()).firstNotNullOfOrNull { idx ->
                    val item = errObj.optJSONObject(idx)
                    item?.optJSONObject("error") ?: item
                }
                else -> null
            }
            if (resolved != null) {
                val base = listOf("message", "type", "status")
                    .firstNotNullOfOrNull { k -> resolved.optString(k).takeIf { it.isNotBlank() } }
                    ?: resolved.toString()
                val code = resolved.opt("code")?.toString()?.takeIf { it.isNotBlank() }
                    ?: resolved.opt("status")?.toString()?.takeIf { it.isNotBlank() }
                message = if (code != null && code !in base) "$base ($code)" else base
            }
        }
        return SecretRedactor.redact(message, knownSecrets).take(limit)
    }

    fun httpFailure(
        url: String,
        response: Response,
        rawBody: String,
        modelId: String,
        knownSecrets: Collection<String>
    ): ProviderException {
        val host = hostOf(url)
        val detail = extractSafeErrorText(rawBody, knownSecrets)
        val status = response.code
        val retryAfter = parseRetryAfterSeconds(response.header("Retry-After"))
        val category = when (status) {
            401 -> ProviderErrorCategory.AUTH
            403 -> ProviderErrorCategory.FORBIDDEN
            404 -> ProviderErrorCategory.MODEL_NOT_FOUND
            408 -> ProviderErrorCategory.TIMEOUT
            429 -> ProviderErrorCategory.RATE_LIMIT
            400, 422 -> ProviderErrorCategory.BAD_REQUEST
            in 500..599 -> ProviderErrorCategory.SERVER
            else -> ProviderErrorCategory.BAD_REQUEST
        }
        val baseMsg = buildString {
            append("HTTP ").append(status).append(" from ").append(host)
            if (detail.isNotBlank()) append(": ").append(detail)
            if (status == 404 && modelId.isNotBlank()) {
                append(" (requested model \"").append(modelId).append("\")")
            }
        }
        return ProviderException(
            rawMessage = baseMsg,
            category = category,
            httpStatus = status,
            retryAfterSeconds = retryAfter,
            knownSecrets = knownSecrets
        )
    }

    fun ioFailure(
        url: String,
        error: Throwable,
        knownSecrets: Collection<String>
    ): ProviderException {
        if (error is CancellationException) throw error
        if (error is ProviderException) return error
        val host = hostOf(url)
        val category = when (error) {
            is SocketTimeoutException -> ProviderErrorCategory.TIMEOUT
            is UnknownHostException, is ConnectException, is SSLException, is IOException ->
                ProviderErrorCategory.NETWORK
            else -> ProviderErrorCategory.NETWORK
        }
        val msg = when (error) {
            is UnknownHostException -> "Could not resolve $host. Check your internet connection or endpoint URL."
            is SocketTimeoutException -> "Connection to $host timed out."
            is ConnectException -> "Could not connect to $host. Verify the server is running and reachable."
            is SSLException -> "TLS handshake failed talking to $host."
            else -> "Network error talking to $host: ${error.message ?: error.javaClass.simpleName}"
        }
        return ProviderException(msg, category = category, knownSecrets = knownSecrets, cause = error)
    }
}
