package ceui.lisa.slinky.network.artist

import ceui.lisa.slinky.network.Util
import ceui.lisa.slinky.network.rank.RankClient
import ceui.lisa.slinky.network.rank.RankTickets
import ceui.lisa.slinky.network.rank.RankTier
import com.google.gson.JsonParser
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.Query
import java.io.IOException

internal class ArtistHubPlanRequiredException(
    message: String = "查看完整画师专区需要 MAX 会员权限",
) : IOException(message)

internal class ArtistHubUnavailableException(
    message: String = "画师专区快照正在准备中，请稍后再试",
) : IOException(message)

private interface ArtistHubApi {
    @GET("v1/artists/stats")
    suspend fun stats(
        @Query("r18") r18: Int,
    ): Response<ArtistHubStatsResponse>

    @GET("v1/artists/directory")
    suspend fun directory(
        @Header("X-Shaft-Entitlement") ticket: String?,
        @Query("tab") tab: String,
        @Query("kind") kind: String,
        @Query("sort") sort: String,
        @Query("tag") tag: String?,
        @Query("tool") tool: String?,
        @Query("accept_request") acceptRequest: Int?,
        @Query("has_profile") hasProfile: Int?,
        @Query("r18") r18: Int,
        @Query("ai") ai: String?,
        @Query("limit") limit: Int,
        @Query("cursor") cursor: String?,
    ): Response<ArtistHubDirectoryResponse>

    @GET("v1/artists/search")
    suspend fun search(
        @Header("X-Shaft-Entitlement") ticket: String?,
        @Query("q") q: String,
        @Query("accept_request") acceptRequest: Int?,
        @Query("r18") r18: Int,
        @Query("ai") ai: String?,
        @Query("limit") limit: Int,
        @Query("cursor") cursor: String?,
    ): Response<ArtistHubSearchResponse>
}

/**
 * First-party client for Pixshaft Artist Hub (`/v1/artists/stats`, `/v1/artists/directory`,
 * `/v1/artists/search`). Shares [RankTickets] with [RankClient] so plan checks, sessions,
 * entitlement tickets, and membership upgrade invalidations stay completely unified.
 */
internal class ArtistHubClient(
    pixshaftUrl: HttpUrl,
    http: OkHttpClient,
    private val tickets: RankTickets,
    private val currentUid: () -> Long,
) {
    private val api: ArtistHubApi = Retrofit.Builder()
        .baseUrl(pixshaftUrl)
        .client(http)
        .addConverterFactory(GsonConverterFactory.create(Util.gson))
        .build()
        .create(ArtistHubApi::class.java)

    suspend fun invalidatePlanNow(uid: Long) {
        tickets.invalidatePlan(uid)
    }

    suspend fun stats(r18: Int = 0): ArtistHubStatsResponse {
        val response = api.stats(r18 = r18.coerceIn(0, 2))
        return response.checked()
    }

    suspend fun directory(
        query: ArtistHubQuery,
        r18: Int = 0,
        limit: Int = DEFAULT_LIMIT,
        cursor: String? = null,
    ): ArtistHubPage {
        val uid = currentUid()
        var access = tickets.get(uid, RankTier.MAX)
        if (access.previewOnly && (cursor != null || !query.allowsFirstPagePreview())) {
            throw ArtistHubPlanRequiredException()
        }
        val safeR18 = r18.coerceIn(0, 2)
        val acceptReq = if (query.acceptRequest) 1 else null
        val hasProf = if (query.hasProfile) 1 else null
        val aiParam = if (query.excludeAi) "exclude" else null
        val cleanTag = query.tag?.trim()?.takeIf { it.isNotEmpty() }
        val cleanTool = query.tool?.trim()?.takeIf { it.isNotEmpty() }

        suspend fun request(ticket: String?): Response<ArtistHubDirectoryResponse> {
            check(currentUid() == uid)
            return api.directory(
                ticket = ticket,
                tab = query.apiTab,
                kind = query.kind.apiValue,
                sort = query.sort.apiValue,
                tag = cleanTag,
                tool = cleanTool,
                acceptRequest = acceptReq,
                hasProfile = hasProf,
                r18 = safeR18,
                ai = aiParam,
                limit = limit,
                cursor = cursor,
            ).also { check(currentUid() == uid) }
        }

        val initialTicket = access.ticket
        var response = request(initialTicket)
        if (initialTicket != null && (response.isDirectoryPreview() || response.planRequired())) {
            access = tickets.get(uid, RankTier.MAX, rejected = initialTicket)
            val replacement = access.ticket
            if (replacement != null) {
                response.errorBody()?.close()
                response = request(replacement)
                if (response.isDirectoryPreview() || response.planRequired()) {
                    tickets.discard(uid, replacement)
                }
            }
        }
        val body = response.checked()
        val preview = response.isDirectoryPreview() || access.previewOnly
        val next = body.next_cursor?.takeUnless { preview || it.isBlank() || it == cursor }
        return ArtistHubPage(
            artists = body.artists.orEmpty().filterNotNull(),
            nextCursor = next,
            preview = preview,
            total = body.total,
        )
    }

    suspend fun search(
        q: String,
        acceptRequest: Boolean = false,
        excludeAi: Boolean = false,
        r18: Int = 0,
        limit: Int = DEFAULT_LIMIT,
        cursor: String? = null,
    ): ArtistHubPage {
        val cleanQuery = q.trim()
        require(cleanQuery.isNotEmpty()) { "Search query must not be blank" }
        val uid = currentUid()
        var access = tickets.get(uid, RankTier.MAX)
        if (access.previewOnly) {
            throw ArtistHubPlanRequiredException("站内极速检索画师需要 MAX 会员权限")
        }
        val safeR18 = r18.coerceIn(0, 2)
        val acceptReq = if (acceptRequest) 1 else null
        val aiParam = if (excludeAi) "exclude" else null

        suspend fun request(ticket: String?): Response<ArtistHubSearchResponse> {
            check(currentUid() == uid)
            return api.search(
                ticket = ticket,
                q = cleanQuery,
                acceptRequest = acceptReq,
                r18 = safeR18,
                ai = aiParam,
                limit = limit,
                cursor = cursor,
            ).also { check(currentUid() == uid) }
        }

        val initialTicket = access.ticket
        var response = request(initialTicket)
        if (initialTicket != null && response.planRequired()) {
            access = tickets.get(uid, RankTier.MAX, rejected = initialTicket)
            val replacement = access.ticket
            if (replacement != null) {
                response.errorBody()?.close()
                response = request(replacement)
                if (response.planRequired()) {
                    tickets.discard(uid, replacement)
                }
            }
        }
        val body = response.checked()
        val next = body.next_cursor?.takeUnless { it.isBlank() || it == cursor }
        return ArtistHubPage(
            artists = body.artists.orEmpty().filterNotNull(),
            nextCursor = next,
            preview = false,
            total = body.total,
        )
    }

    private fun Response<ArtistHubDirectoryResponse>.isDirectoryPreview(): Boolean =
        body()?.preview == true || headers()["X-Shaft-Rank-Preview"] == "1"

    private fun Response<*>.errorCode(): String? {
        return runCatching {
            val raw = errorBody()?.source()?.peek()?.readUtf8().orEmpty()
            if (raw.isBlank()) return null
            val json = JsonParser.parseString(raw).asJsonObject
            val error = json.get("error") ?: return null
            when {
                error.isJsonObject -> error.asJsonObject.get("code")?.asString
                error.isJsonPrimitive -> error.asString
                else -> null
            }
        }.getOrNull()
    }

    private fun Response<*>.planRequired(): Boolean =
        code() == 403 && errorCode() == "plan_required"

    private fun <T> Response<T>.checked(): T {
        body()?.let { return it }
        val errCode = errorCode()
        errorBody()?.close()
        when {
            code() == 426 -> throw IOException("请更新 Clover 后再查看画师专区")
            code() == 403 && errCode == "plan_required" -> throw ArtistHubPlanRequiredException()
            code() == 503 || errCode == "artist_hub_unavailable" -> throw ArtistHubUnavailableException()
            code() == 429 -> throw IOException("请求过于频繁，请稍后再试")
            else -> throw IOException("画师专区加载失败（HTTP ${code()}）")
        }
    }

    companion object {
        const val DEFAULT_LIMIT = 30

        val instance: ArtistHubClient by lazy {
            val rank = RankClient.instance
            ArtistHubClient(
                pixshaftUrl = rank.pixshaftUrl,
                http = rank.sharedHttp,
                tickets = rank.tickets,
                currentUid = rank.uidProvider,
            )
        }
    }
}
