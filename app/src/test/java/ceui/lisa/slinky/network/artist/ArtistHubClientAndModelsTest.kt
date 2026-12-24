package ceui.lisa.slinky.network.artist

import ceui.lisa.slinky.BuildConfig
import ceui.lisa.slinky.models.ImageUrls
import ceui.lisa.slinky.models.Novel
import ceui.lisa.slinky.models.User
import ceui.lisa.slinky.network.Util
import ceui.lisa.slinky.network.rank.RankClient
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtistHubClientAndModelsTest {

    private val v2 = MockWebServer()
    private val pix = MockWebServer()
    private var uid = 7L
    private var clock = 100L

    private fun hubClient(key: String = ""): ArtistHubClient {
        val rankClient = RankClient(
            v2Url = v2.url("/").toString(),
            pixshaftUrl = pix.url("/").toString(),
            signingKey = key,
            currentUid = { uid },
            deviceId = { "test-device" },
            clock = { clock },
        )
        return ArtistHubClient(
            pixshaftUrl = rankClient.pixshaftUrl,
            http = rankClient.sharedHttp,
            tickets = rankClient.tickets,
            currentUid = rankClient.uidProvider,
        )
    }

    @After
    fun tearDown() {
        v2.shutdown()
        pix.shutdown()
    }

    private fun config(owned: String = "max", gate: Boolean = true) = MockResponse().setBody(
        """{"uid":$uid,"rankGateEnabled":$gate,"serverTime":1000,
            "plan":{"owned":"$owned","ownedExpiresAt":null,"effective":"$owned"}}""",
    )

    private fun session(token: String) = MockResponse().setBody(
        """{"uid":$uid,"token_type":"Bearer","access_token":"ps_at_$token","refresh_token":"ps_rt_$token"}""",
    )

    private fun ticket(value: String, tier: String = "max") = MockResponse().setBody(
        """{"ticket":"$value","tier":"$tier","ttlSec":1800}""",
    )

    @Test
    fun `enum arg parsers fall back safely on unknown values`() {
        assertEquals(ArtistHubTab.EXPLORE, ArtistHubTab.fromArg(null))
        assertEquals(ArtistHubTab.REQUEST, ArtistHubTab.fromArg("request"))
        assertEquals(ArtistHubTab.TAGS, ArtistHubTab.fromArg("tags"))
        assertEquals(ArtistHubTab.ARCHIVE, ArtistHubTab.fromArg("archive"))
        assertEquals(ArtistHubTab.EXPLORE, ArtistHubTab.fromArg("bogus"))

        assertEquals(ArtistHubKind.ALL, ArtistHubKind.fromApi(null))
        assertEquals(ArtistHubKind.MANGA, ArtistHubKind.fromApi("manga"))
        assertEquals(ArtistHubSort.P50, ArtistHubSort.fromApi("p50"))
        assertEquals(ArtistHubSort.POPULAR, ArtistHubSort.fromApi("unknown"))
    }

    @Test
    fun `query preview rules allow default explore page 1 and gate advanced lenses`() {
        val defaultQuery = ArtistHubQuery()
        assertTrue(defaultQuery.allowsFirstPagePreview())
        assertFalse(defaultQuery.hasActiveExploreFilters())

        assertFalse(defaultQuery.copy(apiTab = "request").allowsFirstPagePreview())
        assertFalse(defaultQuery.copy(kind = ArtistHubKind.ILLUST).allowsFirstPagePreview())
        assertFalse(defaultQuery.copy(sort = ArtistHubSort.P50).allowsFirstPagePreview())
        assertFalse(defaultQuery.copy(tag = "オリジナル").allowsFirstPagePreview())
        assertFalse(defaultQuery.copy(tool = "csp").allowsFirstPagePreview())
        assertFalse(defaultQuery.copy(acceptRequest = true).allowsFirstPagePreview())
        assertFalse(defaultQuery.copy(hasProfile = true).allowsFirstPagePreview())
        assertFalse(defaultQuery.copy(excludeAi = true).allowsFirstPagePreview())

        assertTrue(defaultQuery.copy(acceptRequest = true).hasActiveExploreFilters())
        assertTrue(defaultQuery.copy(hasProfile = true).hasActiveExploreFilters())
        assertTrue(defaultQuery.copy(excludeAi = true).hasActiveExploreFilters())
    }

    @Test
    fun `displayablePreviewNovels filters out placeholder covers consistently`() {
        val noCover = Novel(id = 1L, image_urls = ImageUrls(medium = "https://s.pximg.net/common/images/novel_thumb/101.jpg"))
        val nullCover = Novel(id = 3L, image_urls = null)
        val realCover = Novel(id = 2L, image_urls = ImageUrls(medium = "https://i.pximg.net/novel/cover2.jpg"))
        val item = ArtistHubItem(
            user = User(id = 42L),
            illusts = emptyList(),
            novels = listOf(noCover, nullCover, realCover),
        )
        assertEquals(listOf(2L), item.displayablePreviewNovels().map { it.id })
    }

    @Test
    fun `formatArtistHubMetricsSummary formats compact Chinese metrics without redundant request label`() {
        val item = ArtistHubItem(
            user = User(id = 10L, name = "Mika"),
            profile = ArtistHubProfile(
                has_profile = true,
                is_accept_request = true,
                total_illusts = 120,
                total_manga = 5,
                illust_series = 2,
            ),
            stats = ArtistHubArtistStats(
                corpus_works = 42,
                p50_bookmarks = 6800,
            ),
            badge_text = "约稿中 · 中位 6.8千藏",
        )
        assertEquals("中位 6.8千藏 · 收录 42/125 作 · 连载作者", formatArtistHubMetricsSummary(item))
    }

    @Test
    fun `narrowing r18 resets tag selections and mountKey isolates uid and r18`() {
        assertTrue(shouldResetTagsOnRatingChange(previousR18 = 2, nextR18 = 0))
        assertTrue(shouldResetTagsOnRatingChange(previousR18 = 2, nextR18 = 1))
        assertTrue(shouldResetTagsOnRatingChange(previousR18 = 1, nextR18 = 0))
        assertFalse(shouldResetTagsOnRatingChange(previousR18 = 0, nextR18 = 0))
        assertFalse(shouldResetTagsOnRatingChange(previousR18 = 0, nextR18 = 2))

        val q = ArtistHubQuery(apiTab = "all", tag = "女の子")
        assertTrue(q.mountKey(uid = 100L, r18 = 0) != q.mountKey(uid = 100L, r18 = 2))
        assertTrue(q.mountKey(uid = 100L, r18 = 0) != q.mountKey(uid = 200L, r18 = 0))
    }

    @Test
    fun `stats endpoint is public and maps 503 artist_hub_unavailable cleanly`() = runBlocking {
        val client = hubClient("unit-key")
        pix.enqueue(
            MockResponse().setBody(
                """{
                  "ok": true,
                  "built_at": 1798081526076,
                  "total_artists": 64777,
                  "profiled_artists": 4777,
                  "accept_request_artists": 379,
                  "hero_banners": ["https://i.pximg.net/bg1.jpg"],
                  "tool_buckets": [{"key": "csp", "label": "Clip Studio Paint", "count": 182}],
                  "hot_tags": [{"name": "オリジナル", "artist_count": 5120, "request_count": 88}]
                }""",
            ),
        )
        val stats = client.stats(r18 = 2)
        assertTrue(stats.ok)
        assertEquals(64777, stats.total_artists)
        assertEquals("csp", stats.safeToolBuckets().single().safeKey)
        assertEquals(88, stats.safeHotTags().single().request_count)
        val req = pix.takeRequest()
        assertEquals("/v1/artists/stats?r18=2", req.path)
        assertNull(req.getHeader("X-Shaft-Entitlement"))
        assertEquals(BuildConfig.VERSION_CODE.toString(), req.getHeader("X-Shaft-App-Version"))

        pix.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":"artist_hub_unavailable"}"""))
        val err = runCatching { client.stats(r18 = 0) }.exceptionOrNull()
        assertTrue(err is ArtistHubUnavailableException)
    }

    @Test
    fun `directory and search send identical query parameters and first-party entitlement tickets`() = runBlocking {
        val client = hubClient("unit-key")
        pix.enqueue(config(owned = "max", gate = true))
        pix.enqueue(session("s1"))
        pix.enqueue(ticket("max-ticket", "max"))
        pix.enqueue(
            MockResponse().setBody(
                """{
                  "tab": "request",
                  "total": 379,
                  "next_cursor": "cur_2",
                  "artists": [
                    {
                      "user": {"id": 35363347, "name": "狐猫", "account": "kitsune-neko", "is_accept_request": true},
                      "illusts": [],
                      "novels": [],
                      "profile": {
                        "has_profile": true,
                        "is_accept_request": true,
                        "background_image_url": "https://i.pximg.net/bg.jpg",
                        "comment_snippet": "Commissions open!",
                        "tool": "CLIP STUDIO PAINT EX",
                        "tool_group": "csp",
                        "total_illusts": 120
                      },
                      "stats": {"corpus_works": 42, "total_bookmarks": 500000, "p50_bookmarks": 8500},
                      "top_tags": ["オリジナル", "女の子"]
                    }
                  ]
                }""",
            ),
        )

        val query = ArtistHubQuery(
            apiTab = "request",
            kind = ArtistHubKind.ILLUST,
            sort = ArtistHubSort.P50,
            tag = "オリジナル",
            tool = "csp",
            acceptRequest = true,
            hasProfile = true,
            excludeAi = true,
        )
        val dirPage = client.directory(query = query, r18 = 1, cursor = "cur_1")
        assertFalse(dirPage.preview)
        assertEquals("cur_2", dirPage.nextCursor)
        assertEquals(35363347L, dirPage.artists.single().user?.id)
        assertEquals(true, dirPage.artists.single().user?.is_accept_request)

        // Drain config, session, ticket requests
        assertEquals("/v1/config?uid=7", pix.takeRequest().path)
        assertEquals("/v1/auth/session", pix.takeRequest().path)
        assertEquals("/v1/entitlement/rank-ticket", pix.takeRequest().path)
        val dirReq = pix.takeRequest()
        assertEquals("max-ticket", dirReq.getHeader("X-Shaft-Entitlement"))
        assertNull(dirReq.getHeader("Authorization"))
        val dirUrl = dirReq.requestUrl!!
        assertEquals("/v1/artists/directory", dirUrl.encodedPath())
        assertEquals("request", dirUrl.queryParameter("tab"))
        assertEquals("illust", dirUrl.queryParameter("kind"))
        assertEquals("p50", dirUrl.queryParameter("sort"))
        assertEquals("オリジナル", dirUrl.queryParameter("tag"))
        assertEquals("csp", dirUrl.queryParameter("tool"))
        assertEquals("1", dirUrl.queryParameter("accept_request"))
        assertEquals("1", dirUrl.queryParameter("has_profile"))
        assertEquals("1", dirUrl.queryParameter("r18"))
        assertEquals("exclude", dirUrl.queryParameter("ai"))
        assertEquals("30", dirUrl.queryParameter("limit"))
        assertEquals("cur_1", dirUrl.queryParameter("cursor"))

        // Search reuses the cached MAX ticket without re-bootstrapping
        pix.enqueue(MockResponse().setBody("""{"q":"mika","total":1,"next_cursor":null,"artists":[{"user":{"id":99,"name":"Mika"}}]}"""))
        val searchPage = client.search(q = " mika ", acceptRequest = true, excludeAi = true, r18 = 0)
        assertEquals(99L, searchPage.artists.single().user?.id)
        val searchReq = pix.takeRequest()
        assertEquals("max-ticket", searchReq.getHeader("X-Shaft-Entitlement"))
        val searchUrl = searchReq.requestUrl!!
        assertEquals("/v1/artists/search", searchUrl.encodedPath())
        assertEquals("mika", searchUrl.queryParameter("q"))
        assertEquals("1", searchUrl.queryParameter("accept_request"))
        assertEquals("exclude", searchUrl.queryParameter("ai"))
        assertEquals("0", searchUrl.queryParameter("r18"))
    }

    @Test
    fun `gated free accounts preview default explore page 1 and block advanced filters or search`() = runBlocking {
        val client = hubClient("unit-key")
        pix.enqueue(config(owned = "free", gate = true))
        pix.enqueue(MockResponse().setBody("""{"next_cursor":"more","artists":[]}"""))

        val preview = client.directory(ArtistHubQuery(), r18 = 0)
        assertTrue(preview.preview)
        assertNull(preview.nextCursor)

        assertTrue(
            runCatching { client.directory(ArtistHubQuery(apiTab = "request")) }.exceptionOrNull()
                is ArtistHubPlanRequiredException,
        )
        assertTrue(
            runCatching { client.directory(ArtistHubQuery(), cursor = "next_1") }.exceptionOrNull()
                is ArtistHubPlanRequiredException,
        )
        assertTrue(
            runCatching { client.search(q = "mika") }.exceptionOrNull()
                is ArtistHubPlanRequiredException,
        )
    }

    @Test
    fun `ungated server allows free accounts across all lenses and instant search`() = runBlocking {
        val client = hubClient("unit-key")
        pix.enqueue(config(owned = "free", gate = false))
        pix.enqueue(session("free_s"))
        pix.enqueue(ticket("", "free"))
        pix.enqueue(MockResponse().setBody("""{"next_cursor":"p2","artists":[]}"""))
        pix.enqueue(MockResponse().setBody("""{"next_cursor":null,"artists":[]}"""))

        val page = client.directory(ArtistHubQuery(apiTab = "request", acceptRequest = true), r18 = 0)
        assertFalse(page.preview)
        assertEquals("p2", page.nextCursor)

        val search = client.search(q = "35363347")
        assertFalse(search.preview)
    }

    @Test
    fun `Gson parses ArtistHubDirectoryResponse with full profile and stats cleanly`() {
        val json = """{"tab":"all","total":1,"artists":[{"user":{"id":1,"name":"A","is_accept_request":true},"profile":{"has_profile":true,"tool":"SAI","tool_group":"sai","total_illusts":50},"stats":{"corpus_works":12,"p50_bookmarks":1200},"top_tags":["風景"]}]}"""
        val parsed = Util.gson.fromJson(json, ArtistHubDirectoryResponse::class.java)
        val artists = parsed.artists.orEmpty().filterNotNull()
        assertEquals(1, artists.size)
        val first = artists.single()
        assertEquals("sai", first.profile?.tool_group)
        assertEquals(12, first.stats?.corpus_works)
        assertEquals(listOf("風景"), first.safeTopTags())
        assertTrue(first.safeIllusts().isEmpty())
        assertTrue(first.safeNovels().isEmpty())
        assertTrue(first.displayablePreviewNovels().isEmpty())
    }

    @Test
    fun `Gson missing or null collection fields never throw NPE across stats and directory models`() {
        val sparseStats = Util.gson.fromJson("""{"ok":true}""", ArtistHubStatsResponse::class.java)
        assertTrue(sparseStats.safeHeroBanners().isEmpty())
        assertTrue(sparseStats.safeToolBuckets().isEmpty())
        assertTrue(sparseStats.safeHotTags().isEmpty())

        val nullCollectionsStats = Util.gson.fromJson(
            """{"ok":true,"hero_banners":[null,"  ","https://i.pximg.net/a.jpg"],"tool_buckets":[null,{"key":"csp","label":"CSP","count":3}],"hot_tags":[null,{"name":"","artist_count":1},{"name":"風景","artist_count":5}]}""",
            ArtistHubStatsResponse::class.java,
        )
        assertEquals(listOf("https://i.pximg.net/a.jpg"), nullCollectionsStats.safeHeroBanners())
        assertEquals(listOf("csp"), nullCollectionsStats.safeToolBuckets().map { it.safeKey })
        assertEquals(listOf("風景"), nullCollectionsStats.safeHotTags().map { it.safeName })

        val sparseDir = Util.gson.fromJson(
            """{"artists":[null,{"user":{"id":77,"name":"NoLists"},"illusts":null,"novels":[null],"top_tags":[null,"  ","原创"]}]}""",
            ArtistHubDirectoryResponse::class.java,
        )
        val item = sparseDir.artists.orEmpty().filterNotNull().single()
        assertTrue(item.safeIllusts().isEmpty())
        assertTrue(item.safeNovels().isEmpty())
        assertEquals(listOf("原创"), item.safeTopTags())
        assertTrue(item.displayablePreviewNovels().isEmpty())
    }
}
