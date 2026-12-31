package at.koerb.update

import at.koerb.data.KoerbRepository
import at.koerb.sources.arr
import at.koerb.sources.at
import at.koerb.sources.bool
import at.koerb.sources.lenientJson
import at.koerb.sources.obj
import at.koerb.sources.string
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/** "0.5.1", compared number by number: 0.10.0 is newer than 0.9.2. */
class AppVersion private constructor(private val numbers: List<Int>) : Comparable<AppVersion> {
    override fun compareTo(other: AppVersion): Int {
        for (i in 0 until maxOf(numbers.size, other.numbers.size)) {
            val order = numbers.getOrElse(i) { 0 }.compareTo(other.numbers.getOrElse(i) { 0 })
            if (order != 0) return order
        }
        return 0
    }

    override fun equals(other: Any?) = other is AppVersion && compareTo(other) == 0
    override fun hashCode() = numbers.dropLastWhile { it == 0 }.hashCode()
    override fun toString() = numbers.joinToString(".")

    companion object {
        private val FORM = Regex("""v?(\d{1,5}(?:\.\d{1,5}){1,3})""")

        /** Null for anything but plain numbers, such as "v0.6.0-test". */
        fun parse(text: String?): AppVersion? = text?.let(FORM::matchEntire)?.let { AppVersion(it.groupValues[1].split('.').map(String::toInt)) }
    }
}

/** A newer version than the installed one. [news]: what it brings, in German; empty when the release doesn't say. */
data class AppUpdate(val version: String, val news: List<String>)

/** [notice]: show it by itself; otherwise the user said "Später", and only Einstellungen mentions it. */
data class UpdateState(val enabled: Boolean, val update: AppUpdate?, val notice: Boolean)

/**
 * Asks GitHub about once a day, when the app is opened, whether there is a newer version. Only tells the user: the download
 * is theirs to start, from an address that stands in the app ([DOWNLOAD_PAGE]) and not in the answer.
 */
class UpdateChecker(
    private val repository: KoerbRepository,
    private val http: HttpClient,
    installed: String?,
    private val clock: Clock = Clock.System,
) {
    private val installed = AppVersion.parse(installed)
    private val mutex = Mutex()

    val state: Flow<UpdateState> = combine(
        repository.observeUpdateCheckEnabled(),
        repository.observeFoundUpdate(),
        repository.observeUpdatePostponed(),
    ) { enabled, found, postponed ->
        val update = found?.takeIf { enabled && isNewer(it.version) }
        val later = postponed != null && postponed.first == update?.version && clock.now() - postponed.second in (-1).days..REMIND_AFTER
        UpdateState(enabled, update, notice = update != null && !later)
    }

    /** Does nothing when switched off or asked recently. Without a connection nothing changes, and the next try is an hour later at the earliest. */
    suspend fun checkIfDue() = mutex.withLock {
        if (installed == null || !repository.updateCheckEnabled()) return@withLock
        val now = clock.now()
        val next = repository.nextUpdateCheck()
        // further away than any gap: the phone's clock was set back
        if (next != null && now < next && next - now <= GAP) return@withLock
        repository.setNextUpdateCheck(now + RETRY)
        val answer = try {
            http.get(RELEASES).bodyAsText()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return@withLock
        }
        val newest = parse(answer) ?: return@withLock
        repository.setNextUpdateCheck(now + GAP)
        // switched off in the meantime
        if (repository.updateCheckEnabled()) repository.setFoundUpdate(newest.takeIf { isNewer(it.version) })
    }

    suspend fun setEnabled(enabled: Boolean) {
        repository.setUpdateCheckEnabled(enabled)
        if (enabled) checkIfDue()
    }

    suspend fun later(update: AppUpdate) = repository.postponeUpdate(update.version, clock.now())

    private fun isNewer(version: String): Boolean {
        val other = AppVersion.parse(version)
        return installed != null && other != null && other > installed
    }

    companion object {
        /** Not /releases/latest: it finds nothing, because all of Körb's releases are pre-releases. */
        const val RELEASES = "https://api.github.com/repos/Brueggy/koerb/releases?per_page=5"
        const val DOWNLOAD_PAGE = "https://jonasbrueckner.eu/koerb/"

        /** Less than a day, so that opening the app a little earlier than yesterday still counts. */
        val GAP = 20.hours
        val RETRY = 1.hours
        val REMIND_AFTER = 7.days

        private const val MAX_NEWS = 3
        private const val MAX_LENGTH = 120
        private val NEWS_TITLE = Regex("""#+\s*Auf Deutsch\s*""", RegexOption.IGNORE_CASE)
        private val LINK = Regex("""\[([^\]]*)]\([^)]*\)""")
        private val MARKS = Regex("""\*\*|__|`""")

        /** The newest published version with a file to install, or null. Debug builds aren't for everyone, so they don't count. */
        internal fun parse(answer: String): AppUpdate? {
            val releases = runCatching { lenientJson.parseToJsonElement(answer) }.getOrNull().arr() ?: return null
            return releases.mapNotNull { it.obj() }
                .filter { release ->
                    release.bool("draft") != true && release.at("assets").arr().orEmpty().any { asset ->
                        val name = asset.obj()?.string("name").orEmpty()
                        name.endsWith(".apk", ignoreCase = true) && !name.contains("debug", ignoreCase = true)
                    }
                }
                .mapNotNull { release -> AppVersion.parse(release.string("tag_name"))?.let { it to release } }
                .maxByOrNull { it.first }
                ?.let { (version, release) -> AppUpdate(version.toString(), germanNews(release.string("body").orEmpty())) }
        }

        /** The points below the heading "Auf Deutsch", as plain text. The rest of a release's notes is in English. */
        private fun germanNews(notes: String): List<String> = notes.lines().map { it.trim() }
            .dropWhile { !NEWS_TITLE.matches(it) }.drop(1)
            .takeWhile { !it.startsWith("#") }
            .filter { it.startsWith("- ") || it.startsWith("* ") }
            .map { it.drop(2).replace(LINK, "$1").replace(MARKS, "").trim() }
            .filter { it.isNotEmpty() }
            .take(MAX_NEWS)
            .map { if (it.length <= MAX_LENGTH) it else it.take(MAX_LENGTH - 1).trimEnd() + "…" }
    }
}
