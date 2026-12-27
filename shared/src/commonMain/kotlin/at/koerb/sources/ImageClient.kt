package at.koerb.sources

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.call.HttpClientCall
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.UserAgent
import io.ktor.client.plugins.plugin
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.io.IOException
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/**
 * Loads product pictures from the shops' picture servers. The UI only asks for pictures on screen and keeps them on
 * the phone; this client identifies itself like every other request, loads at most two at a time per server and
 * leaves a server alone for an hour once it refuses one.
 */
fun createImageClient(engine: HttpClientEngine? = null, clock: Clock = Clock.System): HttpClient {
    val config: HttpClientConfig<*>.() -> Unit = {
        install(HttpTimeout) {
            requestTimeoutMillis = 20_000
            connectTimeoutMillis = 10_000
        }
        install(UserAgent) { agent = USER_AGENT }
    }
    val client = if (engine != null) HttpClient(engine, config) else HttpClient(config)
    val gate = ImageGate(clock)
    client.plugin(HttpSend).intercept { request -> gate.pass(request.url.host) { execute(request) } }
    return client
}

private class ImageGate(private val clock: Clock) {
    private class Server {
        val permits = Semaphore(2)
        var pausedUntil: Instant? = null
    }

    private val lock = Mutex()
    private val servers = HashMap<String, Server>()

    suspend fun pass(host: String, load: suspend () -> HttpClientCall): HttpClientCall {
        val server = lock.withLock { servers.getOrPut(host) { Server() } }
        return server.permits.withPermit {
            server.pausedUntil?.let { if (clock.now() < it && it - clock.now() <= 1.hours) throw IOException("pictures from $host are paused") }
            load().also { if (it.response.status.value in REFUSED) server.pausedUntil = clock.now() + 1.hours }
        }
    }

    private companion object {
        val REFUSED = setOf(401, 403, 429)
    }
}
