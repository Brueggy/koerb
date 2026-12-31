package at.koerb

import at.koerb.data.KoerbRepository
import at.koerb.sources.createHttpClient
import at.koerb.update.AppUpdate
import at.koerb.update.AppVersion
import at.koerb.update.UpdateChecker
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** The answer's form is GitHub's for Körb's own releases on 31.12.2026, shortened. */
class UpdateCheckerTest {
    private fun release(tag: String, file: String?, body: String = "", draft: Boolean = false) =
        """{"tag_name":"$tag","name":"Körb","draft":$draft,"prerelease":true,"html_url":"https://github.com/Brueggy/koerb/releases/tag/$tag",
           "assets":[${file?.let { """{"name":"$it","size":24759846}""" }.orEmpty()}],"body":"$body"}"""

    private val old = listOf(release("v0.5.1", "koerb-0.5.1.apk"), release("v0.5.0", "koerb-0.5.0-debug.apk"))
    private val notes = """**Smaller.**\r\n\r\n### Changed\r\n- **English** only\r\n\r\n### Auf Deutsch\r\n- **Neues Aussehen:** ruhiger, mit [großen Preisen](https://example.org)\r\n- Körb meldet neue Versionen\r\n\r\n### Install\r\n- Download it"""

    private class TestClock(var time: Instant = Instant.parse("2026-12-31T08:00:00Z")) : Clock {
        override fun now() = time
    }
    private val clock = TestClock()
    private var releases = old
    private var status = HttpStatusCode.OK
    private val asked = mutableListOf<String>()
    private val http = createHttpClient(MockEngine { request ->
        asked += request.url.toString()
        respond("[${releases.joinToString(",")}]", status)
    })
    private val repository = KoerbRepository(FakeDao(), clock)
    private fun checker(installed: String? = "0.5.1") = UpdateChecker(repository, http, installed, clock)

    @Test fun versionsCompareByNumber() {
        fun v(text: String) = AppVersion.parse(text)!!
        assertTrue(v("0.10.0") > v("0.9.2"))
        assertTrue(v("v0.6") > v("0.5.9"))
        assertEquals(v("0.6"), v("v0.6.0"))
        listOf(null, "", "v0.6.0-test", "6", "neu", "0.6.0.0.1", "99999999999.1").forEach { assertNull(AppVersion.parse(it), "$it") }
    }

    @Test fun onlyRealBuildsCount() {
        fun newest(vararg releases: String) = UpdateChecker.parse("[${releases.joinToString(",")}]")?.version
        assertEquals("0.5.1", newest(*old.toTypedArray()))
        // the newest version, not the first in the list
        assertEquals("0.10.0", newest(release("v0.9.0", "koerb-0.9.0.apk"), release("v0.10.0", "koerb-0.10.0.apk")))
        assertEquals("0.5.1", newest(release("v0.7.0", "koerb-0.7.0.apk", draft = true), release("v0.6.1", null), release("v0.6.0", "koerb-0.6.0-debug.apk"), *old.toTypedArray()))
        listOf("", "Not Found", "{\"message\":\"API rate limit exceeded\"}", "[]", "[1,null,{}]", "[{\"tag_name\":\"v9.0.0\",\"assets\":7}]").forEach { assertNull(UpdateChecker.parse(it), it) }
    }

    @Test fun newsAreTheGermanPartWithoutMarkup() {
        assertEquals(
            AppUpdate("0.6.0", listOf("Neues Aussehen: ruhiger, mit großen Preisen", "Körb meldet neue Versionen")),
            UpdateChecker.parse("[${release("v0.6.0", "koerb-0.6.0.apk", notes)}]"),
        )
        assertEquals(emptyList(), UpdateChecker.parse("[${release("v0.6.0", "koerb-0.6.0.apk", "### Changed\\n- English")}]")!!.news)
        val long = "### Auf Deutsch" + (1..9).joinToString("") { "\\n- " + "viel ".repeat(90) }
        val news = UpdateChecker.parse("[${release("v0.6.0", "koerb-0.6.0.apk", long)}]")!!.news
        assertEquals(3, news.size)
        assertTrue(news.all { it.length <= 120 && it.endsWith("…") })
    }

    @Test fun asksOnceADayAndTells() = runTest {
        val checker = checker()
        checker.checkIfDue()
        assertNull(checker.state.first().update)
        releases = listOf(release("v0.6.0", "koerb-0.6.0.apk", notes)) + old
        clock.time += 19.hours
        checker.checkIfDue()
        assertEquals(listOf(UpdateChecker.RELEASES), asked)
        clock.time += 2.hours
        checker.checkIfDue()
        assertEquals(2, asked.size)
        val state = checker.state.first()
        assertEquals("0.6.0" to 2, state.update!!.version to state.update.news.size)
        assertTrue(state.notice)

        // installed: nothing left to say, even before the next check
        assertNull(checker(installed = "0.6.0").state.first().update)
    }

    @Test fun laterMeansAWeekOrTheNextVersion() = runTest {
        releases = listOf(release("v0.6.0", "koerb-0.6.0.apk")) + old
        val checker = checker()
        checker.checkIfDue()
        checker.later(checker.state.first().update!!)
        assertFalse(checker.state.first().notice)
        assertEquals("0.6.0", checker.state.first().update?.version) // Einstellungen still says so
        clock.time += 8.days
        assertTrue(checker.state.first().notice)

        checker.later(checker.state.first().update!!)
        releases = listOf(release("v0.6.1", "koerb-0.6.1.apk")) + releases
        checker.checkIfDue()
        assertTrue(checker.state.first().notice)
    }

    @Test fun withoutAnAnswerNothingChanges() = runTest {
        status = HttpStatusCode.Forbidden
        val checker = checker()
        checker.checkIfDue()
        clock.time += 30.minutes
        checker.checkIfDue()
        assertEquals(1, asked.size)
        assertNull(checker.state.first().update)
        status = HttpStatusCode.OK
        releases = listOf(release("v0.6.0", "koerb-0.6.0.apk"))
        clock.time += 31.minutes
        checker.checkIfDue()
        assertEquals("0.6.0", checker.state.first().update?.version)
        // the phone's clock was set back: not silent until that time comes again
        clock.time -= 30.days
        checker.checkIfDue()
        assertEquals(3, asked.size)
    }

    @Test fun switchedOffItAsksNobody() = runTest {
        releases = listOf(release("v0.6.0", "koerb-0.6.0.apk"))
        val checker = checker()
        checker.setEnabled(false)
        checker.checkIfDue()
        assertEquals(0, asked.size)
        assertFalse(checker.state.first().enabled)
        checker.setEnabled(true)
        assertEquals("0.6.0", checker.state.first().update?.version)
        checker.setEnabled(false)
        assertNull(checker.state.first().update)

        checker(installed = null).setEnabled(true) // unknown version: nothing to compare with
        assertEquals(1, asked.size)
    }
}
