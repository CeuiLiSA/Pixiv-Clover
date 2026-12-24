package ceui.lisa.slinky.network.rank

import ceui.lisa.slinky.BuildConfig
import ceui.lisa.slinky.network.rank.ShaftRank.*
import ceui.lisa.slinky.ui.RankRow
import ceui.lisa.slinky.ui.DiscoverRanksHolder
import ceui.lisa.slinky.ui.formatRankBadge
import ceui.lisa.slinky.ui.formatRankCount
import ceui.lisa.slinky.ui.readPrimeTags
import ceui.lisa.slinky.ui.rows
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class RankClientTest {
    private val v2 = MockWebServer()
    private val pix = MockWebServer()
    private var uid = 7L
    private var clock = 100L
    private fun client(key: String = "") = RankClient(
        v2.url("/").toString(), pix.url("/").toString(), key, { uid }, { "test-device" }, { clock },
    )

    @After fun close() {
        v2.shutdown()
        pix.shutdown()
    }

    @Test fun rankCountsUseCompactChineseUnits() {
        assertEquals("999", formatRankCount(999))
        assertEquals("1千", formatRankCount(1_000))
        assertEquals("9.9千", formatRankCount(9_949))
        assertEquals("1万", formatRankCount(9_950))
        assertEquals("5.8万", formatRankCount(57_859))
        assertEquals("1亿", formatRankCount(99_999_999))
        assertEquals("32.1亿", formatRankCount(3_210_000_000))
    }

    @Test fun onlyMetricsAreShortenedInRankLabels() = runBlocking {
        val client = client()
        v2.enqueue(MockResponse().setBody("""{"items":[{"position":1234,"bookmark_count":57859,
            "bean":{"id":3,"width":20,"height":20,"user":{"id":4,"account":"test"}}}]}"""))
        val year = RankQuery(YEAR, period = "2026")
        val work = client.load(year).payload.rows(year, 0).single() as RankRow.Illustration
        assertEquals("#1234  5.8万 收藏", work.label)
        pix.enqueue(MockResponse().setBody("""{"user_previews":[{"user":{"id":1},
            "badge_text":"中位数 1.2万藏 · 1234 作稳定产出"}]}"""))
        val artists = RankQuery(CONSISTENT)
        val artist = client.load(artists).payload.rows(artists, 0).single() as RankRow.Artist
        assertEquals("#1  中位数 1.2万藏 · 1.2千 作稳定产出", artist.label)
    }

    @Test fun pixivBrandingIsStrippedFromRankBadges() = runBlocking {
        assertEquals("高收藏率 · 29% 收藏率", formatRankBadge("高收藏率 · Pixiv 29% 收藏率"))
        assertEquals("高收藏率 · 21% 收藏率", formatRankBadge("高收藏率 · pixiv 21% 收藏率"))
        assertEquals("1.2万 收藏", formatRankBadge("PIXIV 12345 收藏"))
        assertEquals("高收藏率 · 热门", formatRankBadge("高收藏率 · Pixiv · 热门"))
        assertEquals("", formatRankBadge("Pixiv"))
        assertEquals("高收藏率 · 4.1x 转化指数", formatRankBadge("高收藏率 · 4.1x 转化指数"))
        assertEquals("高藏占比 100%（≥5千藏）· 中位数 3万藏", formatRankBadge("高藏占比 100%（≥5千藏）· 中位数 3万藏"))

        val client = client()
        pix.enqueue(MockResponse().setBody("""{"items":[
            {"position":10,"bookmark_count":4200,"badge_text":"高收藏率 · Pixiv 31% 收藏率",
             "bean":{"id":10,"width":20,"height":20,"user":{"id":1,"account":"a"}}},
            {"position":11,"bookmark_count":4200,"badge_text":"Pixiv",
             "bean":{"id":11,"width":20,"height":20,"user":{"id":2,"account":"b"}}}
        ]}"""))
        val query = RankQuery(CONVERSION)
        val rows = client.load(query).payload.rows(query, 0).map { it as RankRow.Illustration }
        assertEquals("#10  高收藏率 · 31% 收藏率", rows[0].label)
        assertEquals("#11  4.2千 收藏", rows[1].label)
    }

    @Test fun everyBoardHasOneEntryAndUsesItsFirstPartyRoute() = runBlocking {
        val client = client()
        val routes = mapOf(
            BOOKMARK to "most-bookmarked?type=illust", VIEW to "most-viewed?type=illust",
            ARTIST to "artists?sort=total", AI to "most-bookmarked?ai=only",
            YEAR to "most-bookmarked?year=2024", MONTH to "most-bookmarked?month=2024-06",
            UGOIRA to "most-bookmarked?tag=うごイラ", LENGTH to "most-bookmarked?length=long",
            WALLPAPER to "wallpapers?screen=phone", SERIES to "series?type=manga",
            AVERAGE to "artists?sort=avg", TAG to "tag-rank?r18=0",
            CONSISTENT to "consistent-artists?sort=p50", CONVERSION to "conversion-works?scope=all",
            SINGLE to "single-works?scope=all", GALLERY to "gallery-works?tier=8p",
        )
        val links = listOf(RECENT) + DiscoverRanksHolder.shortcuts.keys +
            DiscoverRanksHolder.groups.values.flatten().mapNotNull { it.rank }
        assertEquals(19, links.size)
        assertEquals(routes.keys + setOf(RECENT, TRENDING, PRIME), links.toSet())
        assertTrue(DiscoverRanksHolder.groups["画师"]?.firstOrNull()?.isArtistHub == true)
        routes.forEach { (rank, route) ->
            val cursor = rank in listOf(TAG, CONSISTENT, CONVERSION, SINGLE, GALLERY)
            val server = if (cursor) pix else v2
            server.enqueue(MockResponse().setBody("{}"))
            client.load(RankQuery(rank, period = if (rank == YEAR) "2024" else "2024-06"))
            val sent = server.takeRequest()
            val url = sent.requestUrl!!
            val prefix = if (cursor) "/v1/discover/" else "/api/v1/discover/"
            assertEquals(prefix + route.substringBefore('?'), url.encodedPath())
            assertEquals(route.substringAfter('='), url.queryParameter(route.substringAfter('?').substringBefore('=')))
            assertEquals("30", url.queryParameter("limit"))
            assertEquals(BuildConfig.VERSION_CODE.toString(), sent.getHeader("X-Shaft-App-Version"))
            assertNull(sent.getHeader("Authorization"))
            assertNull(sent.getHeader("X-Shaft-Entitlement"))
        }
        assertThrows(IllegalArgumentException::class.java) { RankQuery(AI, "novel") }
        assertThrows(IllegalArgumentException::class.java) { RankQuery(YEAR).parameters() }
        Unit
    }

    @Test fun hotWorksUseShaftWindowsAndPreserveThemOnPageTwo() = runBlocking {
        val client = client("unit-key")
        for (type in listOf("illust", "manga", "novel")) {
            for (window in listOf(null, "day", "week", "month")) {
                val query = RankQuery(RECENT, type, window)
                val next = v2.url("/api/v1/recent/works?type=$type&offset=60&limit=60" +
                    (window?.let { "&window=$it" } ?: ""))
                v2.enqueue(MockResponse().setBody("""{"next_url":"$next"}"""))
                v2.enqueue(MockResponse().setBody("{}"))
                client.load(query, client.load(query).next)
                val first = v2.takeRequest()
                assertEquals(next.newBuilder().setQueryParameter("offset", "0").build().queryParameterNames(),
                    first.requestUrl!!.queryParameterNames())
                assertEquals(window, first.requestUrl!!.queryParameter("window"))
                assertNull(first.getHeader("X-Shaft-Entitlement"))
                assertEquals(next, v2.takeRequest().requestUrl)
            }
            val trending = RankQuery(TRENDING, type)
            val next = v2.url("/api/v1/trending/works?type=$type&limit=60&offset=60&window=week&sort=bookmark&include_meta=1")
            v2.enqueue(MockResponse().setBody("""{"next_url":"$next"}"""))
            v2.enqueue(MockResponse().setBody("{}"))
            client.load(trending, client.load(trending).next)
            val initial = v2.takeRequest().requestUrl!!
            assertEquals("week", initial.queryParameter("window"))
            assertEquals("bookmark", initial.queryParameter("sort"))
            assertEquals("1", initial.queryParameter("include_meta"))
            assertEquals(next, v2.takeRequest().requestUrl)
        }
        assertEquals(0, pix.requestCount)
    }

    @Test fun primeCatalogUsesFrozenTagKeyAndServerOffset() = runBlocking {
        val client = client("unit-key")
        val key = "a".repeat(64)
        val entry = readPrimeTags("""[{"tag":{"name":"bad"},"file_path":"broken"},
            {"tag":{"name":"test","translated_name":"测试"},"file_path":"pixiv_prime/prime_tag_for_$key.txt"}]""".reader()).single()
        assertEquals(key, entry.key)
        assertEquals("测试", entry.translation)
        assertThrows(IllegalArgumentException::class.java) { RankQuery(PRIME, primeKey = "../test") }
        val query = RankQuery(PRIME, primeKey = entry.key)
        pix.enqueue(MockResponse().setBody("""{"illusts":[null,{"id":2,"width":10,"height":10,
            "user":{"id":1,"account":"test"}}],"next_offset":2}"""))
        pix.enqueue(MockResponse().setBody("""{"illusts":[],"next_offset":null}"""))
        val first = client.load(query)
        assertEquals(2, first.payload.size)
        assertTrue(first.payload.rows(query, 0).single() is RankRow.PrimeIllustration)
        assertEquals("2", first.next)
        assertNull(client.load(query, first.next).next)
        for (offset in listOf("0", "2")) {
            val request = pix.takeRequest()
            assertEquals("/v1/prime/tags/$key/illusts", request.requestUrl!!.encodedPath())
            assertEquals("30", request.requestUrl!!.queryParameter("limit"))
            assertEquals(offset, request.requestUrl!!.queryParameter("offset"))
            assertNull(request.getHeader("Authorization"))
            assertNull(request.getHeader("X-Shaft-Entitlement"))
        }
        assertEquals(0, v2.requestCount)
    }

    @Test fun periodsAndBothPagingSchemes() = runBlocking {
        val client = client()
        v2.enqueue(MockResponse().setBody("""{"years":[{"year":"2019","count":32}]}"""))
        assertEquals("2019", client.periods(RankQuery(YEAR, "novel")).single().key)
        assertEquals("/api/v1/discover/years?type=novel", v2.takeRequest().path)
        v2.enqueue(MockResponse().setBody("""{"months":[{"month":"2026-04","count":88}]}"""))
        assertEquals(88, client.periods(RankQuery(MONTH, "novel")).single().count)
        assertEquals("/api/v1/discover/months?type=illust", v2.takeRequest().path)
        val url = v2.url("/api/v1/discover/series?type=novel&offset=37&limit=30")
        v2.enqueue(MockResponse().setBody("""{"next_url":"$url"}"""))
        v2.enqueue(MockResponse().setBody("{}"))
        val series = RankQuery(SERIES, "novel")
        val next = client.load(series).next
        client.load(series, next)
        v2.takeRequest()
        assertEquals(url, v2.takeRequest().requestUrl)
        for (bad in listOf(pix.url("/api/v1/discover/series"), v2.url("/v1/auth/session"))) {
            assertTrue(runCatching { client.load(series, bad.toString()) }.exceptionOrNull() is IOException)
        }
        for (bad in listOf("type=manga&offset=30", "type=novel&offset=0", "type=novel&offset=30&offset=31")) {
            val target = v2.url("/api/v1/discover/series?limit=30&$bad")
            assertTrue(runCatching { client.load(series, target.toString()) }.exceptionOrNull() is IOException)
        }
        assertEquals(4, v2.requestCount)
        pix.enqueue(MockResponse().setBody("""{"next_cursor":"a+/="}"""))
        pix.enqueue(MockResponse().setBody("""{"preview":true,"next_cursor":"unused"}"""))
        val gallery = RankQuery(GALLERY, "story", restrict = 1)
        val page = client.load(gallery, client.load(gallery).next)
        assertTrue(page.preview)
        assertNull(page.next)
        pix.takeRequest()
        val sent = pix.takeRequest().requestUrl!!
        assertEquals("story", sent.queryParameter("tier"))
        assertEquals("1", sent.queryParameter("r18"))
        assertEquals("a+/=", sent.queryParameter("cursor"))
    }

    private fun config(owned: String = "max", gate: Boolean = true, until: Long? = null) = MockResponse().setBody(
        """{"uid":$uid,"rankGateEnabled":$gate,"serverTime":1000,
            "plan":{"owned":"$owned","ownedExpiresAt":$until,"effective":"max"}}"""
    )
    private fun signature(value: String): String = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec("unit-key".toByteArray(), algorithm))
        doFinal(value.toByteArray()).joinToString("") { "%02x".format(it) }
    }
    private fun session(token: String) = MockResponse().setBody(
        """{"uid":$uid,"token_type":"Bearer","access_token":"ps_at_$token","refresh_token":"ps_rt_$token"}"""
    )
    private fun ticket(value: String, tier: String = "max") = MockResponse().setBody(
        """{"ticket":"$value","tier":"$tier","ttlSec":1800}"""
    )

    @Test fun firstPartySessionRefreshAndEntitlementAreSeparateFromPixiv() = runBlocking {
        val client = client("unit-key")
        v2.enqueue(MockResponse().setBody("{}"))
        client.load(RankQuery(BOOKMARK))
        assertEquals(0, pix.requestCount)
        assertNull(v2.takeRequest().getHeader("X-Shaft-Entitlement"))
        pix.enqueue(config())
        pix.enqueue(session("first"))
        pix.enqueue(MockResponse().setResponseCode(401))
        pix.enqueue(session("second"))
        pix.enqueue(ticket("old"))
        v2.enqueue(MockResponse().setHeader("X-Shaft-Rank-Preview", "1").setBody("{}"))
        pix.enqueue(ticket("new"))
        v2.enqueue(MockResponse().setBody("{}"))
        assertFalse(client.load(RankQuery(WALLPAPER)).preview)
        val config = pix.takeRequest()
        assertEquals("/v1/config?uid=7", config.path)
        assertEquals(signature("7"), config.getHeader("X-Shaft-Sign"))
        assertEquals("clover", config.getHeader("X-Shaft-Flavor"))
        assertNull(config.getHeader("Authorization"))
        val bootstrap = pix.takeRequest()
        assertEquals("/v1/auth/session", bootstrap.path)
        val body = bootstrap.body.readUtf8()
        assertEquals(signature(body), bootstrap.getHeader("X-Shaft-Sign"))
        assertTrue(body.contains("app_hmac"))
        assertNull(bootstrap.getHeader("Authorization"))
        val issuer = pix.takeRequest()
        assertEquals("/v1/entitlement/rank-ticket", issuer.path)
        assertEquals("Bearer ps_at_first", issuer.getHeader("Authorization"))
        assertEquals("2", issuer.getHeader("X-Pixshaft-Auth-Version"))
        assertNull(issuer.getHeader("X-Shaft-Sign"))
        val refresh = pix.takeRequest()
        assertEquals("/v1/auth/token", refresh.path)
        assertNotNull(refresh.getHeader("Idempotency-Key"))
        assertEquals("Bearer ps_at_second", pix.takeRequest().getHeader("Authorization"))
        assertEquals("/v1/entitlement/rank-ticket", pix.takeRequest().path)
        assertEquals("old", v2.takeRequest().getHeader("X-Shaft-Entitlement"))
        val retried = v2.takeRequest()
        assertEquals("new", retried.getHeader("X-Shaft-Entitlement"))
        assertNull(retried.getHeader("Authorization"))
        pix.enqueue(MockResponse().setBody("{}"))
        client.load(RankQuery(TAG))
        assertEquals("new", pix.takeRequest().getHeader("X-Shaft-Entitlement"))
        uid = 8
        pix.enqueue(config("max"))
        pix.enqueue(session("other"))
        pix.enqueue(ticket("pro-only", "pro"))
        pix.enqueue(MockResponse().setBody("{}"))
        client.load(RankQuery(TAG))
        assertEquals("/v1/config?uid=8", pix.takeRequest().path)
        assertEquals("/v1/auth/session", pix.takeRequest().path)
        assertEquals("Bearer ps_at_other", pix.takeRequest().getHeader("Authorization"))
        assertNull(pix.takeRequest().getHeader("X-Shaft-Entitlement"))
    }

    @Test fun rejectedTicketRetriesOnceAndFailedRenewalDoesNotLoop() = runBlocking {
        val client = client("unit-key")
        val query = RankQuery(AVERAGE)
        pix.enqueue(config())
        pix.enqueue(session("ok"))
        pix.enqueue(ticket("initial"))
        v2.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":{"code":"plan_required"}}"""))
        pix.enqueue(ticket("replacement"))
        v2.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"plan_required"}"""))
        val error = runCatching { client.load(query) }.exceptionOrNull()
        assertTrue(error is IOException && error.message.orEmpty().contains("权限"))
        assertEquals(2, v2.requestCount)
        assertEquals(4, pix.requestCount)
        assertEquals("initial", v2.takeRequest().getHeader("X-Shaft-Entitlement"))
        assertEquals("replacement", v2.takeRequest().getHeader("X-Shaft-Entitlement"))
        v2.enqueue(MockResponse().setBody("""{"preview":true}"""))
        assertTrue(client.load(query).preview)
        assertNull(v2.takeRequest().getHeader("X-Shaft-Entitlement"))
        assertEquals(4, pix.requestCount)

        clock += 1_801_000
        pix.enqueue(config())
        pix.enqueue(MockResponse().setResponseCode(503))
        repeat(2) {
            v2.enqueue(MockResponse().setBody("""{"preview":true}"""))
            assertTrue(client.load(query).preview)
            assertNull(v2.takeRequest().getHeader("X-Shaft-Entitlement"))
        }
        assertEquals(6, pix.requestCount)
    }

    @Test fun sameTicketAfterRejectionIsNotResent() = runBlocking {
        val client = client("unit-key")
        pix.enqueue(config())
        pix.enqueue(session("ok"))
        pix.enqueue(ticket("same"))
        pix.enqueue(ticket("same"))
        repeat(2) {
            v2.enqueue(MockResponse().setBody("""{"preview":true}"""))
            assertTrue(client.load(RankQuery(AVERAGE)).preview)
        }
        assertEquals(4, pix.requestCount)
        assertEquals("same", v2.takeRequest().getHeader("X-Shaft-Entitlement"))
        assertNull(v2.takeRequest().getHeader("X-Shaft-Entitlement"))
    }

    @Test fun gatedFiltersOnlyAllowLatestPeriodAndDefaultCursorOption() = runBlocking {
        val client = client("unit-key")
        pix.enqueue(config("free"))
        v2.enqueue(MockResponse().setBody("""{"years":[null,{"year":"2026"},{"year":"2025"}]}"""))
        assertEquals("2026", client.periods(RankQuery(YEAR)).single().key)
        for (rank in listOf(CONSISTENT, CONVERSION, SINGLE, GALLERY)) {
            val filtered = RankQuery(rank, rank.options.keys.last())
            assertTrue(runCatching { client.load(filtered) }.exceptionOrNull() is IOException)
        }
        assertEquals(1, pix.requestCount)
        pix.enqueue(MockResponse().setBody("""{"next_cursor":"more"}"""))
        val page = client.load(RankQuery(GALLERY))
        assertTrue(page.preview)
        assertNull(page.next)
    }

    @Test fun partialConfigDoesNotDiscardAnUnexpiredTicket() = runBlocking {
        val client = client("unit-key")
        pix.enqueue(config())
        pix.enqueue(session("ok"))
        pix.enqueue(ticket("valid"))
        pix.enqueue(MockResponse().setBody("""{"uid":7,"rankGateEnabled":true,"plan":null}"""))
        repeat(2) {
            v2.enqueue(MockResponse().setBody("{}"))
            client.load(RankQuery(AVERAGE))
            assertEquals("valid", v2.takeRequest().getHeader("X-Shaft-Entitlement"))
            clock += 60_000
        }
        assertEquals(4, pix.requestCount)
    }

    @Test fun allFilterValuesSurviveCursorPagingAndFreeBoardsDoNotBootstrap() = runBlocking {
        val client = client("unit-key")
        pix.enqueue(config("free", gate = false))
        pix.enqueue(session("ok"))
        pix.enqueue(ticket("max"))
        pix.enqueue(MockResponse().setBody("""{"next_cursor":"opaque"}"""))
        pix.enqueue(MockResponse().setBody("""{"next_cursor":null}"""))
        val query = RankQuery(CONSISTENT, "hit_rate", restrict = 2)
        val first = client.load(query)
        assertNull(client.load(query, first.next).next)
        assertEquals("/v1/config?uid=7", pix.takeRequest().path)
        pix.takeRequest()
        pix.takeRequest()
        repeat(2) { index ->
            val sent = pix.takeRequest()
            assertEquals("max", sent.getHeader("X-Shaft-Entitlement"))
            assertNull(sent.getHeader("Authorization"))
            val url = sent.requestUrl!!
            assertEquals("hit_rate", url.queryParameter("sort"))
            assertEquals("20", url.queryParameter("min_works"))
            assertEquals("2", url.queryParameter("r18"))
            assertEquals(if (index == 0) null else "opaque", url.queryParameter("cursor"))
        }
        v2.enqueue(MockResponse().setBody("{}"))
        client.load(RankQuery(AI, "manga"))
        val free = v2.takeRequest()
        assertEquals("manga", free.requestUrl!!.queryParameter("type"))
        assertNull(free.getHeader("X-Shaft-Entitlement"))
    }

    @Test fun gatedAccountsDoNotIssueTicketsForUnownedTiersAndCanUpgrade() = runBlocking {
        val client = client("unit-key")
        val query = RankQuery(AVERAGE)
        val url = v2.url("/api/v1/discover/artists?sort=avg&offset=30&limit=30")
        val page = """{"user_previews":[],"next_url":"$url"}"""
        for (plan in listOf(config("free"), config("pro"), config("max", until = 999))) {
            pix.enqueue(plan)
            v2.enqueue(MockResponse().setBody(page))
            val preview = client.load(query)
            assertTrue(preview.preview)
            assertNull(preview.next)
            assertNull(v2.takeRequest().getHeader("X-Shaft-Entitlement"))
            assertEquals("/v1/config?uid=7", pix.takeRequest().path)
            clock += 60_000
        }
        assertEquals(3, pix.requestCount)
        pix.enqueue(config())
        pix.enqueue(session("paid"))
        pix.enqueue(ticket("upgraded"))
        v2.enqueue(MockResponse().setBody(page))
        v2.enqueue(MockResponse().setBody("{}"))
        val next = client.load(query).next
        assertEquals(url.toString(), next)
        client.load(query, next)
        repeat(2) {
            val pageRequest = v2.takeRequest()
            assertEquals("upgraded", pageRequest.getHeader("X-Shaft-Entitlement"))
            assertNull(pageRequest.getHeader("Authorization"))
        }
    }

    @Test fun malformedOrRestrictedWorksDoNotRenumberOtherEntries() = runBlocking {
        val client = client()
        v2.enqueue(MockResponse().setBody("""{"items":[null,{"bean":null},{"bean":{"id":"bad"}},
            {"bean":{"id":4,"x_restrict":1}},{"bean":{"id":6,"title":"Novel"}}]}"""))
        val query = RankQuery(LENGTH)
        val row = client.load(query).payload.rows(query, 30).single() as RankRow.Story
        assertEquals(6L, row.work.id)
        assertTrue(row.label.startsWith("#35 "))
        v2.enqueue(MockResponse().setBody("""{"items":[{"bean":{"id":1,"width":1,"height":1}},
            {"bean":{"id":2,"width":1,"height":1,"user":{"id":42,"account":"ok"}}}]}"""))
        val works = RankQuery(BOOKMARK)
        val illustration = client.load(works).payload.rows(works, 0).single() as RankRow.Illustration
        assertTrue(illustration.label.startsWith("#2 "))
    }
}
