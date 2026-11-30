package ceui.lisa.slinky.ui

import ceui.lisa.slinky.models.AccountResponse
import ceui.lisa.slinky.models.Novel
import ceui.lisa.slinky.models.NovelResponse
import ceui.lisa.slinky.models.User
import ceui.lisa.slinky.network.search.LoanAccount
import ceui.lisa.slinky.network.search.BorrowedSearchKind
import ceui.lisa.slinky.network.search.LoanUser
import ceui.lisa.slinky.network.search.PixshaftBorrowClient
import ceui.lisa.slinky.network.search.PixshaftSearchCache
import ceui.lisa.slinky.network.search.SearchBorrowing
import ceui.lisa.slinky.network.search.SearchCacheKey
import ceui.lisa.slinky.network.Util
import ceui.lisa.slinky.ui.novel.SortType
import ceui.pixiv.nana7mi.session.AccountDispatcher
import ceui.pixiv.nana7mi.session.AccountPayloadUpdater
import ceui.pixiv.nana7mi.session.AccountTokenRefresher
import ceui.pixiv.nana7mi.session.AcquireResult
import ceui.pixiv.nana7mi.session.BorrowSource
import ceui.pixiv.nana7mi.session.BorrowedAccount
import ceui.pixiv.nana7mi.session.InMemoryAccountReportStore
import ceui.pixiv.nana7mi.session.Nana7miSessionEngine
import ceui.pixiv.nana7mi.session.RateLimitInfo
import ceui.pixiv.nana7mi.session.TokenRefreshOutcome
import com.google.gson.JsonObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.util.concurrent.TimeUnit

class PremiumSearchPagerTest {
    @Test
    fun `only the latest queued refresh is sent while the current request finishes`() = runBlocking {
        val requests = SearchPageRequests()
        val sent = mutableListOf<String>()
        val finishFirst = CompletableDeferred<Unit>()
        launch(start = CoroutineStart.UNDISPATCHED) {
            requests.refresh {
                sent += "初音ミク"
                finishFirst.await()
            }
        }
        launch(start = CoroutineStart.UNDISPATCHED) {
            requests.refresh { sent += "崩坏" }
        }
        val latest = launch(start = CoroutineStart.UNDISPATCHED) {
            requests.refresh { sent += "原神" }
        }

        finishFirst.complete(Unit)
        latest.join()
        assertEquals(listOf("初音ミク", "原神"), sent)
    }

    @Test
    fun `null novel list uses the title search fallback`() = runBlocking {
        val absentNovels = Util.gson.fromJson("""{"novels":null}""", NovelResponse::class.java)
        val targets = mutableListOf<String?>()
        val result = searchBorrowedNovels { target ->
            targets += target
            if (target == null) NovelResponse(listOf(Novel(id = 21))) else absentNovels
        }

        assertEquals(listOf("partial_match_for_tags", null), targets)
        assertEquals(listOf(21L), result.novels.map { it.id })
        assertEquals(emptyList<Novel>(), absentNovels.forSharedCache().novels)
    }

    @Test
    fun `free popular search keeps the same loan for pagination and isolates refresh`() = runBlocking {
        val fixture = Fixture()

        assertEquals("sanitized borrowed first cats", fixture.pager.first("cats", SortType.POPULAR))
        assertEquals("sanitized borrowed next", fixture.pager.next(SEARCH_CURSOR))
        assertEquals("sanitized borrowed first dogs", fixture.pager.first("dogs", SortType.POPULAR))
        assertEquals(listOf("Bearer loan-1", "Bearer loan-1", "Bearer loan-2"), fixture.authorizations)
        assertEquals(2, fixture.dispatches)
    }

    @Test
    fun `premium and date sorting use the viewer account`() = runBlocking {
        val fixture = Fixture()
        assertEquals("direct cats date_desc", fixture.pager.first("cats", SortType.DATE_DESC))
        fixture.viewer = User(id = 1, is_premium = true)
        assertEquals("direct cats popular_desc", fixture.pager.first("cats", SortType.POPULAR))
        assertEquals("direct next", fixture.pager.next(SEARCH_CURSOR))
        assertEquals(0, fixture.borrowAttempts)
    }

    @Test
    fun `quota rejection falls back to preview and keeps preview pagination`() = runBlocking {
        val fixture = Fixture().apply {
            rejection = AcquireResult.RateLimited(RateLimitInfo.create { retryAfterSeconds = 60 })
        }

        assertEquals("preview cats", fixture.pager.first("cats", SortType.POPULAR))
        assertEquals("direct next", fixture.pager.next(PREVIEW_CURSOR))
        assertEquals(emptyList<String>(), fixture.authorizations)
    }

    @Test
    fun `disabled borrowing falls back and blank search does not dispatch`() = runBlocking {
        val fixture = Fixture().apply { enabled = false }

        assertEquals("empty", fixture.pager.first(" ", SortType.POPULAR))
        assertEquals("preview cats", fixture.pager.first("cats", SortType.POPULAR))
        assertEquals(1, fixture.borrowAttempts)
        assertEquals(0, fixture.dispatches)
    }

    @Test
    fun `borrowed cursors reject other hosts and accounts`() = runBlocking {
        val fixture = Fixture()
        fixture.pager.first("cats", SortType.POPULAR)

        assertEquals("empty", fixture.pager.next("https://example.com/v1/search/novel?offset=30"))
        assertEquals("empty", fixture.pager.next("https://app-api.pixiv.net/v1/user/detail"))
        fixture.viewer = User(id = 2)
        assertEquals("empty", fixture.pager.next(SEARCH_CURSOR))
        assertEquals(listOf("Bearer loan-1"), fixture.authorizations)
    }

    @Test
    fun `failed renewal ends borrowed pagination`() = runBlocking {
        val fixture = Fixture()
        fixture.pager.first("cats", SortType.POPULAR)
        fixture.now += 120_000

        assertEquals("empty", fixture.pager.next(SEARCH_CURSOR))
        assertEquals(listOf("Bearer loan-1"), fixture.authorizations)
    }

    @Test
    fun `Genshin first and next cache hits render without borrowing or calling Pixiv`() = runBlocking {
        MockWebServer().use { server ->
            try {
                val fixture = Fixture()
                val pager = fixture.novelPager(PixshaftSearchCache(PixshaftBorrowClient(server.url("/").toString(), "test-key"), this))
                server.enqueue(hit(100, SEARCH_CURSOR))
                server.enqueue(hit(101))

                assertEquals(100L, pager.first(" 原神 ", SortType.POPULAR).novels.single().id)
                assertEquals(101L, pager.next(SEARCH_CURSOR).novels.single().id)
                assertEquals(0, fixture.dispatches)
                assertEquals(emptyList<String>(), fixture.authorizations)

                val first = server.readCacheBody("lookup")
                val next = server.readCacheBody("lookup")
                assertEquals("原神", first["keyword"].asString)
                assertEquals(604_800_000L, first["maxAgeMs"].asLong)
                assertEquals("f835f023a1d7f4b7b01fede15211dc958e34ad394162175aa33263151e16c816", first["key"].asString)
                assertEquals("first", first["page"].asString)
                assertEquals("next", next["page"].asString)
                assertNotEquals(first["requestId"].asString, next["requestId"].asString)
                assertEquals(2, server.requestCount)
            } finally {
                coroutineContext.cancelChildren()
            }
        }
    }

    @Test
    fun `default Genshin illustration search shares the Shaft cache key`() {
        val key = SearchCacheKey.first(BorrowedSearchKind.ILLUST, "原神", SortType.POPULAR)
        assertEquals("d8bbb6b0b522033fb5f2e828ad3e6f386f6e299e6115a3d0bfc0a9bde29cf507", key.hash)
    }

    @Test
    fun `next page cache miss reuses charged first page request ID and fills only public data`() = runBlocking {
        MockWebServer().use { server ->
            try {
                val fixture = Fixture()
                val pager = fixture.novelPager(PixshaftSearchCache(PixshaftBorrowClient(server.url("/").toString(), "test-key"), this))
                server.enqueue(hit(100, SEARCH_CURSOR))
                server.enqueue(MockResponse().setBody("""{"hit":false,"storeToken":"next-receipt"}"""))
                server.enqueue(MockResponse().setBody("""{"stored":true}"""))

                pager.first("原神", SortType.POPULAR)
                assertEquals(listOf(102L, 103L), pager.next(SEARCH_CURSOR).novels.map { it.id })

                val first = server.readCacheBody("lookup")
                val next = server.readCacheBody("lookup")
                val stored = server.readCacheBody("store")
                assertEquals(listOf(first["requestId"].asString), fixture.dispatchIds)
                assertEquals(listOf("Bearer loan-1"), fixture.authorizations)
                assertEquals("next-receipt", stored["storeToken"].asString)
                assertEquals(next["key"].asString, stored["key"].asString)
                val published = stored["page"].asJsonObject["novels"].asJsonArray.single().asJsonObject
                assertEquals(102L, published["id"].asLong)
                assertFalse(published.has("is_bookmarked"))
                assertFalse(published["user"].asJsonObject.has("is_followed"))
                assertFalse(published["user"].asJsonObject.has("mail_address"))
            } finally {
                coroutineContext.cancelChildren()
            }
        }
    }

    private fun hit(id: Long, nextUrl: String? = null): MockResponse = MockResponse().setBody(
        Util.gson.toJson(mapOf("hit" to true, "page" to NovelResponse(listOf(Novel(id = id)), nextUrl))),
    )

    private fun MockWebServer.readCacheBody(operation: String): JsonObject {
        val request = requireNotNull(takeRequest(2, TimeUnit.SECONDS))
        assertEquals("/v1/account/nana7mi/search-cache/$operation", request.path)
        return Util.gson.fromJson(request.body.readUtf8(), JsonObject::class.java)
    }

    private class Fixture {
        var viewer = User(id = 1)
        var enabled = true
        var now = 1_000L
        var borrowAttempts = 0
        var dispatches = 0
        var rejection: AcquireResult.Failure<LoanAccount>? = null
        val authorizations = mutableListOf<String>()
        val dispatchIds = mutableListOf<String>()

        private val engine = Nana7miSessionEngine.create<LoanAccount> {
            borrowSource = BorrowSource.of("clover-test")
            clock = object : ceui.pixiv.nana7mi.session.SessionClock {
                override fun wallTimeMillis(): Long = now
                override fun monotonicNanos(): Long = System.nanoTime()
            }
            dispatcher = AccountDispatcher { request ->
                assertEquals(1L, request.requesterUid)
                dispatchIds += requireNotNull(request.requestId)
                val payload = LoanAccount("loan-${++dispatches}", "refresh", 60, LoanUser(2, true))
                rejection ?: AcquireResult.Success(BorrowedAccount.create(payload) {
                    uid = 2
                    accessToken = requireNotNull(payload.access_token)
                    refreshToken = payload.refresh_token
                    updatedAtMs = now
                    expiresAtMs = now + 60_000
                    isPremium = true
                })
            }
            tokenRefresher = AccountTokenRefresher { _, _ -> TokenRefreshOutcome.Failed(IllegalStateException()) }
            payloadUpdater = AccountPayloadUpdater { previous, _, _ -> previous }
            reportStore = InMemoryAccountReportStore()
        }

        val pager = PremiumSearchPager(
            kind = BorrowedSearchKind.NOVEL,
            directSearch = { word, sort -> "direct $word $sort" },
            previewSearch = { word -> "preview $word" },
            borrowedSearch = { word, _, auth ->
                authorizations += auth
                "borrowed first $word"
            },
            directNext = { "direct next" },
            borrowedNext = { _, auth ->
                authorizations += auth
                "borrowed next"
            },
            emptyPage = { "empty" },
            sanitize = { "sanitized $it" },
            pageType = String::class.java,
            publicPage = { it },
            account = { AccountResponse(user = viewer) },
            borrow = {
                borrowAttempts++
                if (enabled) SearchBorrowing(engine.newSession(), idempotencyEnabled = true) else null
            },
        )

        fun novelPager(cache: PixshaftSearchCache) = PremiumSearchPager(
            kind = BorrowedSearchKind.NOVEL,
            directSearch = { _, _ -> error("unexpected direct search") },
            previewSearch = { error("unexpected preview search") },
            borrowedSearch = { _, _, _ -> error("unexpected Pixiv first page") },
            directNext = { error("unexpected direct next page") },
            borrowedNext = { _, auth ->
                authorizations += auth
                NovelResponse(listOf(
                    Novel(id = 102, is_bookmarked = true, user = User(id = 3, is_followed = true, mail_address = "private@test.invalid")),
                    Novel(id = 103, is_mypixiv_only = true),
                ))
            },
            emptyPage = { NovelResponse() },
            sanitize = { it },
            pageType = NovelResponse::class.java,
            publicPage = NovelResponse::forSharedCache,
            account = { AccountResponse(user = viewer) },
            borrow = { SearchBorrowing(engine.newSession(), true, cache, includeSourceInBody = true) },
        )
    }

    private companion object {
        const val SEARCH_CURSOR = "https://app-api.pixiv.net/v1/search/novel?offset=30"
        const val PREVIEW_CURSOR = "https://app-api.pixiv.net/v1/search/popular-preview/novel?offset=30"
    }
}
