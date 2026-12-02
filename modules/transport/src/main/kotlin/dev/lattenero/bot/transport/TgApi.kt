package dev.lattenero.bot.transport

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.client.request.forms.formData
import io.ktor.client.request.forms.submitFormWithBinaryData
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The Bot API call (utils/http.py tg_api): one POST per method, JSON in,
 * JSON out, 35 s budget. The token never appears in an exception —
 * messages are redacted through [TgConfig.redact] before they can reach
 * a log.
 */
class TgApi(
    private val configProvider: () -> TgConfig,
    private val timeout: Duration = DEFAULT_TIMEOUT,
    engineFactory: HttpClientEngineFactory<*> = CIO,
    /**
     * THE CHAT'S WRITE BUDGET (2/12): one per bot throat. Every message
     * write (send/edit/delete/upload) spends one slot; reads (getUpdates,
     * getFile, getMe) never do — the poller long-poll must not starve.
     */
    private val writes: WriteBudget = WriteBudget(),
) : AutoCloseable {

    /** The connect bound — request timeouts never cover the connect phase. */
    private val connectTimeout: Duration = 10.seconds

    private val client = HttpClient(engineFactory) {
        expectSuccess = false
        install(HttpTimeout) {
            requestTimeoutMillis = timeout.inWholeMilliseconds
            socketTimeoutMillis = timeout.inWholeMilliseconds
            // 17/11's measured lesson: the request bound does NOT cover the
            // connect phase — a dead route hung the poller past the watchdog
            connectTimeoutMillis = connectTimeout.inWholeMilliseconds
        }
    }

    @Suppress("TooGenericExceptionCaught", "ThrowsCount") // every failure must pass the redactor — none flies raw
    suspend fun call(method: String, params: JsonObject = JsonObject(emptyMap())): JsonElement {
        // THE BUDGET'S WALL (2/12): a full window refuses BEFORE the wire —
        // the callers skip (renders) or park (notifications) the write
        if (method in WRITE_METHODS && !writes.tryAcquire()) throw WriteBudgetExceeded()
        val cfg = configProvider()
        val url = "${cfg.apiBase}/bot${cfg.token}/$method"
        val resp = try {
            client.post(url) {
                contentType(ContentType.Application.Json)
                setBody(params.toString())
            }
        } catch (e: CancellationException) {
            throw e // structured concurrency: cancellation is never laundered into an IOException
        } catch (e: Exception) { // Python lets urllib's errors fly raw; ours must ALL pass the redactor
            // transport failures carry the URL in their message — the
            // redaction happens HERE, once, before anything can log it
            throw IOException(cfg.redact(e.message ?: e::class.simpleName.orEmpty()), e)
        }
        val body = resp.bodyAsText()
        if (!resp.status.isSuccess()) throw TgHttpException(resp.status.value, body)
        return Json.parseToJsonElement(body)
    }

    /** The Sender's pre-check (2/12): a spent budget parks without failing the breaker. */
    suspend fun writeBudgetHasRoom(): Boolean = writes.hasRoom()

    /**
     * ATTACHMENTS IN (30/10): the Bot API's own download leg — getFile
     * names the file, then a GET on file/bot<token>/<file_path> brings the
     * bytes home (the bot's token, the 20 MB bot law upstream). The target
     * file's parent must exist; the written byte count is the receipt.
     * Every failure passes the redactor — the download URL carries the
     * token, exactly like the POST's.
     */
    @Suppress("TooGenericExceptionCaught", "ThrowsCount") // the redactor law + each refusal its own honest failure
    suspend fun downloadFile(fileId: String, target: File): Long {
        val cfg = configProvider()
        val info = call("getFile", buildJsonObject { put("file_id", fileId) })
        val filePath = ((info as? JsonObject)?.get("result") as? JsonObject)
            ?.get("file_path")?.let { it as? JsonPrimitive }?.takeIf { it.isString }?.content
            ?: throw IOException(cfg.redact("getFile answered no file_path for the download"))
        val url = "${cfg.apiBase}/file/bot${cfg.token}/$filePath"
        val resp = try {
            client.get(url)
        } catch (e: CancellationException) {
            throw e // structured concurrency: cancellation is never laundered into an IOException
        } catch (e: Exception) {
            throw IOException(cfg.redact(e.message ?: e::class.simpleName.orEmpty()), e)
        }
        if (!resp.status.isSuccess()) throw TgHttpException(resp.status.value, resp.bodyAsText())
        val bytes = resp.bodyAsBytes()
        target.writeBytes(bytes)
        return bytes.size.toLong()
    }

    /**
     * FILES OUT (30/10): sendDocument/sendPhoto need multipart/form-data — a
     * local file rides as binary, JSON can only carry URLs and file_ids.
     * `fields` are the plain text parts (chat_id, caption); the file rides
     * under [fileField]. One ≤20 MB file at a time in RAM is the bot's own
     * scale; the filename rides the disposition (Telegram reads it for the
     * document card).
     */
    suspend fun upload(method: String, fields: Map<String, String>, fileField: String, file: File): JsonElement =
        multipart(method, fields, listOf(fileField to file))

    /**
     * AN ALBUM OUT (25/11): sendMediaGroup needs its photos in ONE request —
     * the `media` JSON names them `attach://f0…fn` and each part follows
     * under its own field. Same multipart leg, same redactor law.
     */
    suspend fun uploadAlbum(method: String, fields: Map<String, String>, files: List<File>): JsonElement =
        multipart(
            method,
            fields + ("media" to albumOf(files.size)),
            files.mapIndexed { i, file -> "f$i" to file },
        )

    /**
     * THE MULTIPART LEG: one request — the plain fields first, then one binary
     * part per file under its own field name. The redactor law of [call]: the
     * URL carries the token, nothing flies raw; cancellation is never
     * laundered.
     */
    @Suppress("TooGenericExceptionCaught", "ThrowsCount") // the same redactor law as call()
    private suspend fun multipart(
        method: String,
        fields: Map<String, String>,
        parts: List<Pair<String, File>>,
    ): JsonElement {
        // uploads are writes too (sendDocument/sendPhoto/sendMediaGroup)
        if (!writes.tryAcquire()) throw WriteBudgetExceeded()
        val cfg = configProvider()
        val url = "${cfg.apiBase}/bot${cfg.token}/$method"
        val resp = try {
            client.submitFormWithBinaryData(
                url = url,
                formData = formData {
                    fields.forEach { (name, value) -> append(name, value) }
                    parts.forEach { (field, file) -> append(field, file.readBytes(), octetsOf(file.name)) }
                },
            )
        } catch (e: CancellationException) {
            throw e // structured concurrency: cancellation is never laundered into an IOException
        } catch (e: Exception) {
            throw IOException(cfg.redact(e.message ?: e::class.simpleName.orEmpty()), e)
        }
        val body = resp.bodyAsText()
        if (!resp.status.isSuccess()) throw TgHttpException(resp.status.value, body)
        return Json.parseToJsonElement(body)
    }

    /** The album's manifest: every photo named `attach://fN` in order. */
    private fun albumOf(count: Int): String = JsonArray(
        (0 until count).map { i ->
            buildJsonObject {
                put("type", "photo")
                put("media", "attach://f$i")
            }
        },
    ).toString()

    /** A binary part's headers: octet-stream, the filename in the disposition. */
    private fun octetsOf(name: String): Headers = Headers.build {
        append(HttpHeaders.ContentType, "application/octet-stream")
        append(HttpHeaders.ContentDisposition, "filename=\"$name\"")
    }


    override fun close() = client.close()

    companion object {
        val DEFAULT_TIMEOUT = 35.seconds

        /**
         * The Bot API methods that WRITE to a chat — flood control counts
         * every one of them, edits and deletes included. Reads, the poller's
         * long-poll, the menu registration and callback toasts stay free:
         * gating them would starve the bot's own intake.
         */
        private val WRITE_METHODS = setOf(
            "sendMessage",
            "sendRichMessage",
            "editMessageText",
            "editMessageCaption",
            "editMessageReplyMarkup",
            "deleteMessage",
            "sendPhoto",
            "sendDocument",
            "sendVoice",
            "sendAudio",
            "sendVideo",
            "sendMediaGroup",
            "forwardMessage",
            "copyMessage",
            "sendLocation",
            "setMessageReaction",
        )
    }
}

/**
 * An HTTP failure from the Bot API. Python memoizes the retry_after on
 * the exception because HTTPError's body is single-read (the first
 * caller got the TRUE demand, later readers saw b""); here the value is
 * parsed ONCE at construction — every reader sees the same truth.
 */
class TgHttpException(val code: Int?, bodyText: String) :
    IOException(describe(code, bodyText)) {

    /** utils/http.py _retry_after: the 429's demand in seconds — unreadable
     * body → 5, never below 1, null if it isn't a 429. */
    val retryAfter: Int? = parseRetryAfter(code, message ?: "", bodyText)

    companion object {
        private fun describe(code: Int?, bodyText: String): String {
            val description = try {
                (Json.parseToJsonElement(bodyText) as? JsonObject)
                    ?.get("description") as? JsonPrimitive
            } catch (_: Exception) {
                null
            }
            return "HTTP $code: ${description?.content ?: "request failed"}"
        }

        @Suppress("TooGenericExceptionCaught") // unreadable 429 body → conservative default (Python's bare except)
        private fun parseRetryAfter(
            code: Int?,
            message: String,
            bodyText: String,
        ): Int? {
            // the Python gate reads the exception STRING ("429"/"Too Many");
            // ours knows the status — the description check keeps the parity
            if (code != TOO_MANY && TOO_MANY_TEXT !in message) return null
            return try {
                val params = (Json.parseToJsonElement(bodyText) as? JsonObject)
                    ?.get("parameters") as? JsonObject
                val ra = (params?.get("retry_after") as? JsonPrimitive)?.content?.toIntOrNull() ?: 0
                maxOf(ra, 1)
            } catch (_: Exception) {
                CONSERVATIVE_RETRY_AFTER
            }
        }

        private const val TOO_MANY = 429
        private const val TOO_MANY_TEXT = "Too Many"
        private const val CONSERVATIVE_RETRY_AFTER = 5
    }
}

/** _retry_after(exc) for any throwable: only TgHttpException can answer. */
fun retryAfterOf(t: Throwable): Int? = (t as? TgHttpException)?.retryAfter

/**
 * _message_id(r): the message_id of a sendMessage response, or null.
 * Python: `isinstance(mid, int) and not isinstance(mid, bool)` — a JSON
 * true is not an id.
 */
@Suppress("ReturnCount") // one guard per line — _message_id's exact shape (agent-brain's BusEvents style)
fun messageIdOf(r: JsonElement?): Long? {
    val result = (r as? JsonObject)?.get("result") as? JsonObject ?: return null
    val mid = result["message_id"] as? JsonPrimitive ?: return null
    if (mid.isString || mid.content == "true" || mid.content == "false") return null
    return mid.content.toLongOrNull()
}
