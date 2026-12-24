package ceui.lisa.slinky.network.rank

import android.os.SystemClock
import androidx.lifecycle.LiveData
import androidx.lifecycle.asLiveData
import ceui.lisa.slinky.BuildConfig
import ceui.lisa.slinky.mute.MuteStore
import ceui.lisa.slinky.mute.MuteType
import ceui.lisa.slinky.network.Util
import ceui.lisa.slinky.network.rank.ShaftRank.*
import com.google.gson.JsonElement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.GET
import retrofit2.http.Query
import timber.log.Timber
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** SFW `square_medium` cover candidate returned by the rank-covers aggregation endpoints. */
internal data class RankCoverCandidate(
    val id: Long = 0L,
    val userId: Long = 0L,
    val squareMedium: String,
    val aiType: Int = 0,
)

internal data class DiscoverRankCoversResponse(
    val computed_at: Long = 0L,
    val covers: Map<String, List<DiscoverRankCoverItem?>?>? = null,
)

internal data class DiscoverRankCoverItem(
    val id: Long = 0L,
    val user_id: Long = 0L,
    val square_medium: String? = null,
    val ai_type: Int = 0,
)

internal data class RecentWorksCoverPayload(
    val items: List<RecentWorkCoverItem?>? = null,
)

internal data class RecentWorkCoverItem(
    val bean: JsonElement? = null,
)

internal data class HeroCoverCandidate(
    val id: Long,
    val userId: Long,
    val width: Int,
    val height: Int,
    val imageUrl: String,
)

internal data class DiscoverRankCoversSnapshot(
    val candidatesByRank: Map<ShaftRank, List<RankCoverCandidate>> = emptyMap(),
    val heroCandidates: List<HeroCoverCandidate> = emptyList(),
    val artistHubCandidates: List<RankCoverCandidate> = emptyList(),
)

internal object DiscoverRankCoverResolver {
    private val placeholderCoverPattern =
        Regex("/common/images/(?:limit_|no_profile)", RegexOption.IGNORE_CASE)

    private val coverKeyToRank: Map<String, ShaftRank> = mapOf(
        "conversion_works" to CONVERSION,
        "single_works" to SINGLE,
        "gallery_works" to GALLERY,
        "consistent_artists" to CONSISTENT,
        "tag_rank" to TAG,
        "corpus_library" to PRIME,
        "wallpaper_rank" to WALLPAPER,
        "ugoira_rank" to UGOIRA,
        "ai_rank" to AI,
        "novel_length_rank" to LENGTH,
        "series_rank" to SERIES,
        "artist_avg_rank" to AVERAGE,
        "year_rank" to YEAR,
        "month_rank" to MONTH,
    )

    val defaultRankOrder: List<ShaftRank> = listOf(
        CONVERSION, SINGLE, GALLERY,
        WALLPAPER, UGOIRA, AI, LENGTH, SERIES,
        AVERAGE, CONSISTENT,
        TAG, PRIME,
        YEAR, MONTH,
    )

    fun rankForCoverKey(key: String?): ShaftRank? = key?.trim()?.let(coverKeyToRank::get)

    fun isValidCoverUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val trimmed = url.trim()
        return trimmed.startsWith("https://") && !placeholderCoverPattern.containsMatchIn(trimmed)
    }

    fun parseRankCovers(resp: DiscoverRankCoversResponse?): Map<ShaftRank, List<RankCoverCandidate>> {
        val raw = resp?.covers ?: return emptyMap()
        val parsed = LinkedHashMap<ShaftRank, List<RankCoverCandidate>>(raw.size)
        raw.forEach { (key, list) ->
            val rank = rankForCoverKey(key) ?: return@forEach
            val clean = list.orEmpty().mapNotNull { item ->
                if (item == null) return@mapNotNull null
                val url = item.square_medium?.trim()
                if (!isValidCoverUrl(url)) return@mapNotNull null
                RankCoverCandidate(
                    id = item.id,
                    userId = item.user_id,
                    squareMedium = url!!,
                    aiType = item.ai_type,
                )
            }
            if (clean.isNotEmpty()) {
                parsed[rank] = clean
            }
        }
        return parsed
    }

    fun parseArtistHubCovers(resp: DiscoverRankCoversResponse?): List<RankCoverCandidate> {
        val raw = resp?.covers?.get("artist_hub") ?: return emptyList()
        return raw.mapNotNull { item ->
            if (item == null) return@mapNotNull null
            val url = item.square_medium?.trim()
            if (!isValidCoverUrl(url)) return@mapNotNull null
            RankCoverCandidate(
                id = item.id,
                userId = item.user_id,
                squareMedium = url!!,
                aiType = item.ai_type,
            )
        }
    }

    fun pickArtistHubCoverUrl(
        candidates: List<RankCoverCandidate>,
        usedUrls: Set<String> = emptySet(),
        isAllowed: (RankCoverCandidate) -> Boolean = { true },
    ): String? {
        val eligible = candidates.filter { isValidCoverUrl(it.squareMedium) && isAllowed(it) }
        if (eligible.isEmpty()) return null
        val picked = eligible.firstOrNull { it.squareMedium.trim() !in usedUrls } ?: eligible.first()
        return picked.squareMedium.trim()
    }

    fun parseHeroCandidates(payload: RecentWorksCoverPayload?): List<HeroCoverCandidate> {
        val items = payload?.items ?: return emptyList()
        val out = ArrayList<HeroCoverCandidate>(items.size)
        for (item in items) {
            val obj = item?.bean?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            if (obj.get("visible")?.takeIf { it.isJsonPrimitive }?.asBoolean == false) continue
            val restrict = obj.get("restrict")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
            val xRestrict = obj.get("x_restrict")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
            val sanity = obj.get("sanity_level")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
            if (restrict != 0 || xRestrict != 0 || sanity >= 6) continue
            val tags = obj.get("tags")?.takeIf { it.isJsonArray }?.asJsonArray
            val hasR18Tag = tags?.any { el ->
                val name = when {
                    el.isJsonPrimitive -> el.asString
                    el.isJsonObject -> el.asJsonObject.get("name")?.takeIf { it.isJsonPrimitive }?.asString
                    else -> null
                }
                name == "R-18" || name == "R-18G"
            } == true
            if (hasR18Tag) continue

            val images = obj.get("image_urls")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val url = listOf("large", "medium", "square_medium")
                .firstNotNullOfOrNull { field ->
                    images.get(field)?.takeIf { it.isJsonPrimitive }?.asString?.trim()
                        ?.takeIf(::isValidCoverUrl)
                } ?: continue

            val id = obj.get("id")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
            val userId = obj.get("user")?.takeIf { it.isJsonObject }?.asJsonObject
                ?.get("id")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
            val width = obj.get("width")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
            val height = obj.get("height")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
            out.add(HeroCoverCandidate(id = id, userId = userId, width = width, height = height, imageUrl = url))
        }
        return out
    }

    /**
     * Resolves one distinct SFW `square_medium` URL per ranking card, matching Pixiv-Shaft's
     * cross-card deduplication so sibling cards avoid repeating the same artwork when alternatives exist.
     */
    fun resolveRankCovers(
        candidatesByRank: Map<ShaftRank, List<RankCoverCandidate>>,
        rankOrder: List<ShaftRank> = defaultRankOrder,
        isAllowed: (ShaftRank, RankCoverCandidate) -> Boolean = { _, _ -> true },
    ): Map<ShaftRank, String> {
        if (candidatesByRank.isEmpty()) return emptyMap()
        val resolved = LinkedHashMap<ShaftRank, String>(candidatesByRank.size)
        val usedKeys = HashSet<String>(candidatesByRank.size)
        val order = LinkedHashSet<ShaftRank>().apply {
            addAll(rankOrder)
            addAll(candidatesByRank.keys)
        }
        for (rank in order) {
            val candidates = candidatesByRank[rank]
            if (candidates.isNullOrEmpty()) continue
            val eligible = candidates.filter { candidate ->
                isValidCoverUrl(candidate.squareMedium) && isAllowed(rank, candidate)
            }
            if (eligible.isEmpty()) continue
            val picked = eligible.firstOrNull { candidateDedupKey(it) !in usedKeys } ?: eligible.first()
            usedKeys.add(candidateDedupKey(picked))
            resolved[rank] = picked.squareMedium.trim()
        }
        return resolved
    }

    /**
     * Picks the best SFW backdrop for the wide Hero ("当前最热") card:
     * prefers a landscape recent artwork, falls back to the first eligible recent artwork,
     * then falls back to an available resolved rank cover URL.
     */
    fun pickHeroCoverUrl(
        heroCandidates: List<HeroCoverCandidate>,
        fallbackCovers: Map<ShaftRank, String> = emptyMap(),
        isAllowed: (HeroCoverCandidate) -> Boolean = { true },
    ): String? {
        val eligible = heroCandidates.filter { isValidCoverUrl(it.imageUrl) && isAllowed(it) }
        val picked = eligible.firstOrNull { it.width > 0 && it.height > 0 && it.width > it.height }
            ?: eligible.firstOrNull()
        if (picked != null) return picked.imageUrl
        return fallbackCovers[CONVERSION] ?: fallbackCovers[SINGLE] ?: fallbackCovers.values.firstOrNull()
    }

    private fun candidateDedupKey(candidate: RankCoverCandidate): String =
        if (candidate.id > 0L) "id:${candidate.id}" else "url:${candidate.squareMedium.trim()}"
}

internal class DiscoverRankCoversClient(
    pixshaftUrl: String = "https://pixshaft.com/",
    v2Url: String = BuildConfig.SHAFT_EVENTS_BASE_URL,
) {
    private val http = OkHttpClient.Builder()
        .followRedirects(false)
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            chain.proceed(
                chain.request().newBuilder()
                    .header("X-Shaft-App-Version", BuildConfig.VERSION_CODE.toString())
                    .header("X-Shaft-Flavor", "clover")
                    .build()
            )
        }
        .build()

    private val pixshaftApi: PixshaftCoverApi = Retrofit.Builder()
        .baseUrl(pixshaftUrl.trimEnd('/') + "/")
        .client(http)
        .addConverterFactory(GsonConverterFactory.create(Util.gson))
        .build()
        .create(PixshaftCoverApi::class.java)

    private val v2Api: V2CoverApi = Retrofit.Builder()
        .baseUrl(v2Url.trimEnd('/') + "/")
        .client(http)
        .addConverterFactory(GsonConverterFactory.create(Util.gson))
        .build()
        .create(V2CoverApi::class.java)

    suspend fun fetchPixshaftCoversRaw(): DiscoverRankCoversResponse =
        pixshaftApi.discoverRankCovers()

    suspend fun fetchPixshaftCovers(): Map<ShaftRank, List<RankCoverCandidate>> =
        DiscoverRankCoverResolver.parseRankCovers(fetchPixshaftCoversRaw())

    suspend fun fetchV2Covers(): Map<ShaftRank, List<RankCoverCandidate>> =
        DiscoverRankCoverResolver.parseRankCovers(v2Api.discoverRankCovers())

    suspend fun fetchHeroCandidates(): List<HeroCoverCandidate> =
        DiscoverRankCoverResolver.parseHeroCandidates(v2Api.recentWorks(type = "illust", limit = 12))

    private interface PixshaftCoverApi {
        @GET("v1/discover/rank-covers")
        suspend fun discoverRankCovers(): DiscoverRankCoversResponse
    }

    private interface V2CoverApi {
        @GET("api/v1/discover/rank-covers")
        suspend fun discoverRankCovers(): DiscoverRankCoversResponse

        @GET("api/v1/recent/works")
        suspend fun recentWorks(
            @Query("type") type: String,
            @Query("limit") limit: Int,
        ): RecentWorksCoverPayload
    }

    companion object {
        val instance: DiscoverRankCoversClient by lazy { DiscoverRankCoversClient() }
    }
}

/**
 * Fetches and caches live Discover ranking cover thumbnails from `pixshaft-api` and `shaft-api-v2`
 * in parallel, matching Pixiv-Shaft's Discover hub without shipping static bundled thumbnails.
 */
internal object DiscoverRankCoverStore {
    private const val CACHE_TTL_MS = 5 * 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val generation = AtomicLong(0L)
    @Volatile
    private var lastLoadedElapsedMs = 0L
    @Volatile
    private var refreshJob: Job? = null

    private val _state = MutableStateFlow(DiscoverRankCoversSnapshot())
    val state: StateFlow<DiscoverRankCoversSnapshot> = _state.asStateFlow()
    val stateLiveData: LiveData<DiscoverRankCoversSnapshot> by lazy { state.asLiveData() }

    internal var client: DiscoverRankCoversClient = DiscoverRankCoversClient.instance
    internal var elapsedClock: () -> Long = { SystemClock.elapsedRealtime() }

    fun refreshAsync(force: Boolean = false) {
        val now = elapsedClock()
        val snapshot = _state.value
        val hasAllSources = snapshot.candidatesByRank.size >= 12 && snapshot.heroCandidates.isNotEmpty()
        if (!force && hasAllSources && now - lastLoadedElapsedMs < CACHE_TTL_MS) return
        if (!force && refreshJob?.isActive == true) return

        val gen = generation.incrementAndGet()
        refreshJob?.cancel()
        refreshJob = scope.launch {
            launch {
                val raw = safeFetchNullable("pixshaft") { client.fetchPixshaftCoversRaw() }
                if (gen == generation.get() && raw != null) {
                    val parsed = DiscoverRankCoverResolver.parseRankCovers(raw)
                    val artistHub = DiscoverRankCoverResolver.parseArtistHubCovers(raw)
                    if (parsed.isNotEmpty() || artistHub.isNotEmpty()) {
                        _state.update {
                            it.copy(
                                candidatesByRank = it.candidatesByRank + parsed,
                                artistHubCandidates = if (artistHub.isNotEmpty()) artistHub else it.artistHubCandidates,
                            )
                        }
                        lastLoadedElapsedMs = elapsedClock()
                    }
                }
            }
            launch {
                val parsed = safeFetch("v2") { client.fetchV2Covers() }
                if (gen == generation.get() && parsed.isNotEmpty()) {
                    _state.update { it.copy(candidatesByRank = it.candidatesByRank + parsed) }
                    lastLoadedElapsedMs = elapsedClock()
                }
            }
            launch {
                val hero = safeFetch("recent") { client.fetchHeroCandidates() }
                if (gen == generation.get() && hero.isNotEmpty()) {
                    _state.update { it.copy(heroCandidates = hero) }
                    lastLoadedElapsedMs = elapsedClock()
                }
            }
        }
    }

    fun resolveForDisplay(snapshot: DiscoverRankCoversSnapshot = _state.value): Pair<String?, Map<ShaftRank, String>> {
        val covers = DiscoverRankCoverResolver.resolveRankCovers(
            candidatesByRank = snapshot.candidatesByRank,
            isAllowed = { _, candidate ->
                (candidate.id <= 0L || !MuteStore.isMuted(MuteType.ILLUST, candidate.id.toString())) &&
                    (candidate.userId <= 0L || !MuteStore.isUserMuted(candidate.userId))
            },
        )
        val heroUrl = DiscoverRankCoverResolver.pickHeroCoverUrl(
            heroCandidates = snapshot.heroCandidates,
            fallbackCovers = covers,
            isAllowed = { candidate ->
                (candidate.id <= 0L || !MuteStore.isMuted(MuteType.ILLUST, candidate.id.toString())) &&
                    (candidate.userId <= 0L || !MuteStore.isUserMuted(candidate.userId))
            },
        )
        return heroUrl to covers
    }

    fun resolveArtistHubCover(
        snapshot: DiscoverRankCoversSnapshot = _state.value,
        usedCovers: Collection<String> = emptyList(),
    ): String? {
        return DiscoverRankCoverResolver.pickArtistHubCoverUrl(
            candidates = snapshot.artistHubCandidates,
            usedUrls = usedCovers.toHashSet(),
            isAllowed = { candidate ->
                (candidate.id <= 0L || !MuteStore.isMuted(MuteType.ILLUST, candidate.id.toString())) &&
                    (candidate.userId <= 0L || !MuteStore.isUserMuted(candidate.userId))
            },
        )
    }

    private suspend fun <T> safeFetchNullable(source: String, block: suspend () -> T): T? {
        return withContext(Dispatchers.IO) {
            try {
                block()
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Exception) {
                Timber.d(err, "Discover rank covers (%s) fetch skipped", source)
                null
            }
        }
    }

    private suspend fun <T> safeFetch(source: String, block: suspend () -> T): T {
        return withContext(Dispatchers.IO) {
            try {
                block()
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Exception) {
                Timber.d(err, "Discover rank covers (%s) fetch skipped", source)
                @Suppress("UNCHECKED_CAST")
                when (source) {
                    "recent" -> emptyList<HeroCoverCandidate>() as T
                    else -> emptyMap<ShaftRank, List<RankCoverCandidate>>() as T
                }
            }
        }
    }
}
