package ceui.lisa.slinky.network.rank

import ceui.lisa.slinky.network.rank.ShaftRank.*
import ceui.lisa.slinky.ui.DiscoverRanksHolder
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoverRankCoversTest {

    @Test
    fun `cover key mapping covers every Discover category rank card`() {
        val mapped = listOf(
            "conversion_works", "single_works", "gallery_works",
            "wallpaper_rank", "ugoira_rank", "ai_rank", "novel_length_rank", "series_rank",
            "artist_avg_rank", "consistent_artists",
            "tag_rank", "corpus_library",
            "year_rank", "month_rank",
        ).mapNotNull(DiscoverRankCoverResolver::rankForCoverKey).toSet()

        val allDiscoverCardRanks = DiscoverRanksHolder.groups.values.flatten().mapNotNull { it.rank }.toSet()
        assertEquals(allDiscoverCardRanks, mapped)
        assertNull(DiscoverRankCoverResolver.rankForCoverKey("unknown_key"))
    }

    @Test
    fun `isValidCoverUrl allows https artwork URLs and rejects http or Pixiv placeholders`() {
        assertTrue(DiscoverRankCoverResolver.isValidCoverUrl("https://i.pximg.net/c/540x540_10_webp/img-master/img/1_p0_square1200.jpg"))
        assertFalse(DiscoverRankCoverResolver.isValidCoverUrl("http://i.pximg.net/1.jpg"))
        assertFalse(DiscoverRankCoverResolver.isValidCoverUrl("https://s.pximg.net/common/images/limit_r18_360.png"))
        assertFalse(DiscoverRankCoverResolver.isValidCoverUrl("https://s.pximg.net/common/images/no_profile.png"))
        assertFalse(DiscoverRankCoverResolver.isValidCoverUrl("   "))
        assertFalse(DiscoverRankCoverResolver.isValidCoverUrl(null))
    }

    @Test
    fun `resolveRankCovers deduplicates across sibling cards and respects mute predicate`() {
        val dupUrl = "https://i.pximg.net/c/540x540_10_webp/img-master/img/100_p0_square1200.jpg"
        val altUrl = "https://i.pximg.net/c/540x540_10_webp/img-master/img/200_p0_square1200.jpg"
        val mutedUrl = "https://i.pximg.net/c/540x540_10_webp/img-master/img/300_p0_square1200.jpg"
        val thirdUrl = "https://i.pximg.net/c/540x540_10_webp/img-master/img/400_p0_square1200.jpg"

        val resolved = DiscoverRankCoverResolver.resolveRankCovers(
            candidatesByRank = mapOf(
                CONVERSION to listOf(
                    RankCoverCandidate(id = 100L, userId = 1L, squareMedium = dupUrl),
                ),
                SINGLE to listOf(
                    RankCoverCandidate(id = 100L, userId = 1L, squareMedium = dupUrl),
                    RankCoverCandidate(id = 200L, userId = 2L, squareMedium = altUrl),
                ),
                GALLERY to listOf(
                    RankCoverCandidate(id = 300L, userId = 999L, squareMedium = mutedUrl),
                    RankCoverCandidate(id = 400L, userId = 4L, squareMedium = thirdUrl),
                ),
            ),
            isAllowed = { _, c -> c.userId != 999L },
        )

        assertEquals(dupUrl, resolved[CONVERSION])
        assertEquals(altUrl, resolved[SINGLE])
        assertEquals(thirdUrl, resolved[GALLERY])
    }

    @Test
    fun `pickHeroCoverUrl filters R18 and prefers landscape artwork with cover fallback`() {
        val portrait = HeroCoverCandidate(1L, 10L, 600, 1000, "https://i.pximg.net/portrait.jpg")
        val landscape = HeroCoverCandidate(2L, 11L, 1200, 800, "https://i.pximg.net/landscape.jpg")
        assertEquals(
            "https://i.pximg.net/landscape.jpg",
            DiscoverRankCoverResolver.pickHeroCoverUrl(listOf(portrait, landscape)),
        )
        assertEquals(
            "https://i.pximg.net/fallback.jpg",
            DiscoverRankCoverResolver.pickHeroCoverUrl(
                heroCandidates = emptyList(),
                fallbackCovers = mapOf(CONVERSION to "https://i.pximg.net/fallback.jpg"),
            ),
        )
    }

    @Test
    fun `DiscoverRankCoversClient fetches pixshaft and v2 rank-covers plus SFW recent hero`() = runBlocking {
        MockWebServer().use { pix ->
            MockWebServer().use { v2 ->
                pix.enqueue(
                    MockResponse().setBody(
                        """{
                          "computed_at": 1800000000000,
                          "covers": {
                            "conversion_works": [
                              {"id": 101, "user_id": 11, "square_medium": "https://i.pximg.net/conv.jpg", "ai_type": 1}
                            ],
                            "corpus_library": [
                              {"id": 102, "user_id": 0, "square_medium": "https://i.pximg.net/prime.jpg", "ai_type": 0}
                            ]
                          }
                        }"""
                    )
                )
                v2.enqueue(
                    MockResponse().setBody(
                        """{
                          "computed_at": 1800000000000,
                          "covers": {
                            "wallpaper_rank": [
                              {"id": 201, "user_id": 21, "square_medium": "https://i.pximg.net/wall.jpg", "ai_type": 1}
                            ]
                          }
                        }"""
                    )
                )
                v2.enqueue(
                    MockResponse().setBody(
                        """{
                          "items": [
                            {
                              "bean": {
                                "id": 900,
                                "x_restrict": 1,
                                "width": 1200,
                                "height": 800,
                                "image_urls": {"large": "https://i.pximg.net/nsfw.jpg"},
                                "user": {"id": 50}
                              }
                            },
                            {
                              "bean": {
                                "id": 901,
                                "x_restrict": 0,
                                "sanity_level": 2,
                                "width": 1200,
                                "height": 700,
                                "image_urls": {"large": "https://i.pximg.net/hero_sfw.jpg"},
                                "user": {"id": 51}
                              }
                            }
                          ]
                        }"""
                    )
                )

                val client = DiscoverRankCoversClient(
                    pixshaftUrl = pix.url("/").toString(),
                    v2Url = v2.url("/").toString(),
                )
                val pixCovers = client.fetchPixshaftCovers()
                val v2Covers = client.fetchV2Covers()
                val hero = client.fetchHeroCandidates()

                assertEquals("https://i.pximg.net/conv.jpg", pixCovers[CONVERSION]?.single()?.squareMedium)
                assertEquals("https://i.pximg.net/prime.jpg", pixCovers[PRIME]?.single()?.squareMedium)
                assertEquals("https://i.pximg.net/wall.jpg", v2Covers[WALLPAPER]?.single()?.squareMedium)
                assertEquals(1, hero.size)
                assertEquals("https://i.pximg.net/hero_sfw.jpg", hero.single().imageUrl)

                assertEquals("/v1/discover/rank-covers", pix.takeRequest().path)
                assertEquals("/api/v1/discover/rank-covers", v2.takeRequest().path)
                assertEquals("/api/v1/recent/works?type=illust&limit=12", v2.takeRequest().path)
            }
        }
    }

    @Test
    fun `artist_hub cover parsing and deduplication picks unused SFW thumbnail`() {
        val dupUrl = "https://i.pximg.net/c/540x540_10_webp/img-master/img/101_p0_square1200.jpg"
        val uniqueUrl = "https://i.pximg.net/c/540x540_10_webp/img-master/img/202_p0_square1200.jpg"
        val resp = DiscoverRankCoversResponse(
            computed_at = 1800000000000L,
            covers = mapOf(
                "artist_hub" to listOf(
                    DiscoverRankCoverItem(id = 101L, user_id = 11L, square_medium = dupUrl),
                    DiscoverRankCoverItem(id = 202L, user_id = 22L, square_medium = uniqueUrl),
                ),
            ),
        )
        val parsed = DiscoverRankCoverResolver.parseArtistHubCovers(resp)
        assertEquals(2, parsed.size)
        assertEquals(
            uniqueUrl,
            DiscoverRankCoverResolver.pickArtistHubCoverUrl(parsed, usedUrls = setOf(dupUrl)),
        )
        assertEquals(
            dupUrl,
            DiscoverRankCoverResolver.pickArtistHubCoverUrl(parsed, usedUrls = emptySet()),
        )
    }
}
