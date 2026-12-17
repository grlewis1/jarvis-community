package dev.jarvis.terminal

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Exchanges the one-time code from a `jarvis://pair?url=<hub>&code=<code>` link for an access
 * token at `POST {hub}/api/pair`.
 *
 * This request is deliberately unauthenticated: the pairing code is the credential. The returned
 * token is saved by the caller into [HubConfig] and never displayed or logged.
 */
object HubPairing {

    sealed interface Result {
        data class Success(
            val hubUrl: String,
            val token: String,
            val assistantName: String,
        ) : Result

        data class Failure(val message: String) : Result
    }

    private val json = "application/json".toMediaType()

    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    suspend fun exchange(rawUrl: String, rawCode: String, client: String): Result =
        withContext(Dispatchers.IO) {
            val base = HubConfig.normalizeHubUrl(rawUrl)
                ?: return@withContext Result.Failure(
                    "That pairing link does not contain a valid hub address.",
                )
            val code = rawCode.trim()
            if (code.isEmpty()) {
                return@withContext Result.Failure(
                    "That pairing link is missing its pairing code.",
                )
            }

            val payload = JSONObject()
                .put("code", code)
                .put("client", client)
                .toString()
            val request = Request.Builder()
                .url("$base/api/pair")
                .header("Accept", "application/json")
                .post(payload.toRequestBody(json))
                .build()

            try {
                http.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    val parsed = runCatching { JSONObject(body) }.getOrNull()
                    if (!response.isSuccessful || parsed?.optBoolean("ok", true) == false) {
                        val serverMessage = parsed
                            ?.optString("error")
                            ?.takeIf { it.isNotBlank() }
                            ?: parsed?.optString("message")?.takeIf { it.isNotBlank() }
                        val message = when {
                            serverMessage != null -> serverMessage
                            response.code == 401 ->
                                "That pairing code is invalid or has expired. Ask your hub for a new one."
                            else -> "The hub refused the pairing request (HTTP ${response.code})."
                        }
                        return@withContext Result.Failure(message)
                    }

                    val token = parsed?.optString("token").orEmpty().trim()
                    if (token.isEmpty()) {
                        return@withContext Result.Failure(
                            "The hub accepted the request but returned no access token.",
                        )
                    }
                    val returnedUrl = HubConfig.normalizeHubUrl(
                        parsed?.optString("hubUrl").orEmpty(),
                    ) ?: base
                    Result.Success(
                        hubUrl = returnedUrl,
                        token = token,
                        assistantName = parsed?.optString("assistantName").orEmpty(),
                    )
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Result.Failure(
                    "Could not reach the hub at $base: ${t.message ?: t.javaClass.simpleName}",
                )
            }
        }
}
