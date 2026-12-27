package at.koerb.sources

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.ResponseException
import io.ktor.client.plugins.UserAgent
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.IOException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** Honest identification: a private, non-commercial app. Don't disguise it as a browser. */
const val USER_AGENT = "Koerb/0.1 (private non-commercial price tracker)"

val lenientJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
}

fun createHttpClient(engine: HttpClientEngine? = null): HttpClient {
    val config: HttpClientConfig<*>.() -> Unit = {
        install(ContentNegotiation) { json(lenientJson) }
        install(HttpTimeout) {
            requestTimeoutMillis = 20_000
            connectTimeoutMillis = 10_000
        }
        install(UserAgent) { agent = USER_AGENT }
        defaultRequest { headers.append(HttpHeaders.Accept, ContentType.Application.Json.toString()) }
        expectSuccess = true
    }
    return if (engine != null) HttpClient(engine, config) else HttpClient(config)
}

/** Keeps at least [minGap] between requests to the same chain. */
class PoliteGate(private val minGap: Duration = 1.seconds, private val clock: Clock = Clock.System) {
    private val mutex = Mutex()
    private var last: Instant? = null

    suspend fun <T> pass(block: suspend () -> T): T = mutex.withLock {
        last?.let { previous ->
            val wait = minGap - (clock.now() - previous)
            // at most the gap itself: "previous" lies in the future after the phone's clock was set back
            if (wait.isPositive()) delay(minOf(wait, minGap))
        }
        try {
            block()
        } finally {
            last = clock.now()
        }
    }
}

// --- Defensive JSON access: shop APIs change without notice, so never fail on a missing field. ---

internal fun JsonElement?.obj(): JsonObject? = this as? JsonObject
internal fun JsonElement?.arr(): JsonArray? = this as? JsonArray

internal fun JsonObject.at(vararg path: String): JsonElement? {
    var current: JsonElement? = this
    for (key in path) current = (current as? JsonObject)?.get(key)
    return current?.takeUnless { it is JsonNull }
}

internal fun JsonObject.string(vararg path: String): String? =
    (at(*path) as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }

internal fun JsonObject.double(vararg path: String): Double? {
    val primitive = at(*path) as? JsonPrimitive ?: return null
    return primitive.doubleOrNull ?: primitive.content.replace(',', '.').toDoubleOrNull()
}

internal fun JsonObject.bool(vararg path: String): Boolean? = (at(*path) as? JsonPrimitive)?.booleanOrNull

internal fun JsonObject.firstString(vararg keys: String): String? = keys.firstNotNullOfOrNull { string(it) }
internal fun JsonObject.firstDouble(vararg keys: String): Double? = keys.firstNotNullOfOrNull { double(it) }

/** A number in a shop's answer, such as how many hits there are on all pages. */
internal fun intIn(body: String, vararg path: String): Int? = lenientJson.parseToJsonElement(body).obj()?.double(*path)?.toInt()

/** How long to leave a shop alone after [e]: only when it refused the request; its own Retry-After counts, up to an hour. */
internal fun shopPause(e: Throwable): Duration? {
    val response = (e as? ResponseException)?.response ?: return null
    if (response.status.value !in setOf(401, 403, 429)) return null
    val asked = response.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull()?.seconds ?: MIN_PAUSE
    return asked.coerceIn(MIN_PAUSE, MAX_PAUSE)
}

private val MIN_PAUSE = 5.minutes
internal val MAX_PAUSE = 1.hours

/**
 * Short German text for a failed shop request, shown next to the chain's name ("Lidl – lehnt die Anfrage
 * gerade ab (Fehler 401)"). Ktor's own messages contain the whole request URL, which says nothing to users.
 */
fun shopErrorText(e: Throwable): String = when (e) {
    is ResponseException -> when (val code = e.response.status.value) {
        401, 403 -> "lehnt die Anfrage gerade ab (Fehler $code), später nochmal versuchen"
        404 -> "Seite nicht gefunden (Fehler 404)"
        429 -> "zu viele Anfragen, später nochmal versuchen"
        in 500..599 -> "Server-Problem beim Shop (Fehler $code)"
        else -> "Fehler $code"
    }
    is HttpRequestTimeoutException, is ConnectTimeoutException, is SocketTimeoutException -> "keine Antwort (Zeitüberschreitung)"
    is SerializationException -> "unerwartete Antwort vom Shop"
    is SourceException, is ShopPausedException -> e.message ?: "Fehler"
    is IOException -> "keine Verbindung"
    else -> e.message?.take(80) ?: "Fehler"
}
