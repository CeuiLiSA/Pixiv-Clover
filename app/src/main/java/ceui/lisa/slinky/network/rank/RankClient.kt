package ceui.lisa.slinky.network.rank

import android.os.SystemClock
import ceui.lisa.slinky.BuildConfig
import ceui.lisa.slinky.models.User
import ceui.lisa.slinky.network.Settings
import ceui.lisa.slinky.network.Util
import ceui.lisa.slinky.network.requireGlobalPref
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.Url
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

internal class RankPayload(
    val items: List<Work?>?,
    val user_previews: List<Artist?>?,
    val tags: List<Tag?>?,
    val next_url: String?,
    val next_cursor: String?,
    val preview: Boolean?,
    val complete: Boolean?,
    val illusts: List<JsonElement?>?,
    val next_offset: Int?,
) {
    class Work(
        val bean: JsonElement?, val badge_text: String?, val position: Int,
        val bookmark_count: Long, val view_count: Long, val score: Double,
        val series_id: Long, val title: String?, val user: User?, val cover_bean: JsonElement?,
        val work_count: Int, val total_bookmarks: Long,
    )
    class Artist(
        val user: User?, val illusts: List<JsonElement>?, val badge_text: String?,
        val total_bookmarks: Long, val work_count: Int,
    )
    class Tag(val name: String?, val count: Int, val preview: List<String>?)
    val size get() = items?.size ?: user_previews?.size ?: tags?.size ?: illusts?.size ?: 0
}

internal data class RankPage(val payload: RankPayload, val next: String?, val preview: Boolean)
internal class PeriodOptions(val years: List<Period?>?, val months: List<Period?>?)
internal class Period(val year: String?, val month: String?, val count: Int) {
    val key get() = year ?: month.orEmpty()
}

private interface RankApi {
    @GET suspend fun periods(@Url url: HttpUrl): Response<PeriodOptions>
    @GET suspend fun page(
        @Url url: HttpUrl,
        @Header("X-Shaft-Entitlement") ticket: String?,
    ): Response<RankPayload>
}

internal class RankClient(
    v2Url: String,
    pixshaftUrl: String,
    signingKey: String,
    private val currentUid: () -> Long,
    deviceId: () -> String,
    clock: () -> Long,
) {
    private val v2 = HttpUrl.get(v2Url.trimEnd('/') + "/")
    private val pixshaft = HttpUrl.get(pixshaftUrl)
    private val http = OkHttpClient.Builder()
        .followRedirects(false)
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder()
                .header("X-Shaft-App-Version", BuildConfig.VERSION_CODE.toString()).build())
        }.build()
    private val retrofit = Retrofit.Builder().baseUrl(pixshaft).client(http)
        .addConverterFactory(GsonConverterFactory.create(Util.gson)).build()
    private val api = retrofit.create(RankApi::class.java)
    internal val tickets = RankTickets(
        retrofit.newBuilder().client(http.newBuilder().callTimeout(5, TimeUnit.SECONDS).build())
            .build().create(RankAuthApi::class.java),
        signingKey, deviceId, currentUid, clock,
    )
    internal val sharedHttp: OkHttpClient get() = http
    internal val pixshaftUrl: HttpUrl get() = pixshaft
    internal val uidProvider: () -> Long get() = currentUid

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    suspend fun invalidatePlanNow(uid: Long) {
        tickets.invalidatePlan(uid)
    }

    fun invalidatePlan(uid: Long) {
        scope.launch { invalidatePlanNow(uid) }
    }

    suspend fun periods(query: RankQuery): List<Period> {
        require(query.rank.hasPeriod)
        val year = query.rank == ShaftRank.YEAR
        val path = if (year) "years" else "months"
        val url = v2.newBuilder().addPathSegments("api/v1/discover/$path")
            .addQueryParameter("type", if (year) query.option else "illust").build()
        val uid = currentUid()
        val options = api.periods(url).checked()
        val choices = (if (year) options.years else options.months).orEmpty()
            .filterNotNull().filter { it.key.isNotBlank() }
        val access = tickets.get(uid, query.rank.tier)
        check(currentUid() == uid)
        return if (access.previewOnly) choices.take(1) else choices
    }

    suspend fun load(query: RankQuery, next: String? = null): RankPage {
        val rank = query.rank
        val url = pageUrl(query, next)
        val uid = currentUid()
        var access = tickets.get(uid, rank.tier)
        if (access.previewOnly && (next != null || (rank.usesCursor && query.option != rank.defaultOption))) {
            throw IOException("当前账号没有查看完整榜单的权限")
        }
        suspend fun request(value: String?): Response<RankPayload> {
            check(currentUid() == uid)
            return api.page(url, value).also { check(currentUid() == uid) }
        }
        val ticket = access.ticket
        var response = request(ticket)
        if (ticket != null && (response.isPreview() || response.planRequired())) {
            access = tickets.get(uid, rank.tier, rejected = ticket)
            val replacement = access.ticket
            if (replacement != null) {
                response.errorBody()?.close()
                response = request(replacement)
                if (response.isPreview() || response.planRequired()) tickets.discard(uid, replacement)
            }
        }
        val page = response.checked()
        val continuation = when {
            rank == ShaftRank.PRIME -> page.next_offset?.takeIf { it > (next?.toInt() ?: 0) }?.toString()
            rank.usesCursor -> page.next_cursor
            else -> page.next_url
        }
        val preview = response.isPreview() || access.previewOnly
        return RankPage(page, continuation?.takeUnless { preview || it.isBlank() || it == next }, preview)
    }

    private fun pageUrl(query: RankQuery, next: String?): HttpUrl {
        val rank = query.rank
        if (rank == ShaftRank.PRIME) {
            val key = requireNotNull(query.primeKey)
            val offset = if (next == null) 0 else next.toIntOrNull()?.takeIf { it > 0 }
                ?: throw IOException("标签翻页位置无效")
            return pixshaft.newBuilder().addPathSegments("v1/${rank.endpoint}/$key/illusts").apply {
                query.parameters().forEach { (name, value) -> addQueryParameter(name, value) }
                setQueryParameter("offset", offset.toString())
            }.build()
        }
        val base = if (rank.usesCursor) pixshaft else v2
        val path = when {
            rank.usesCursor -> "v1/discover/"
            rank.hotWorks -> "api/v1/"
            else -> "api/v1/discover/"
        }
        val endpoint = base.newBuilder().addPathSegments(path + rank.endpoint).build()
        if (!rank.usesCursor && next != null) {
            // The V2 server preserves the entire query except offset. Several free and paid
            // boards share a path, so an origin/path check alone cannot bind the ticket to a board.
            val url = HttpUrl.parse(next)
            val params = query.parameters()
            if (url == null || url.newBuilder().query(null).build() != endpoint ||
                url.querySize() != params.size || url.queryParameterNames() != params.keys ||
                params.any { (key, value) -> key != "offset" && url.queryParameter(key) != value } ||
                (url.queryParameter("offset")?.toIntOrNull() ?: 0) <= 0
            ) {
                throw IOException("榜单翻页地址无效")
            }
            return url
        }
        return endpoint.newBuilder().apply {
            query.parameters().forEach { (key, value) -> addQueryParameter(key, value) }
            if (next != null) addQueryParameter("cursor", next)
        }.build()
    }

    private fun Response<RankPayload>.isPreview() =
        body()?.preview == true || headers()["X-Shaft-Rank-Preview"] == "1"

    private fun Response<*>.planRequired(): Boolean {
        if (code() != 403) return false
        return runCatching {
            val json = JsonParser.parseString(errorBody()!!.source().peek().readUtf8()).asJsonObject
            val error = json.get("error")
            (if (error.isJsonObject) error.asJsonObject.get("code") else error).asString == "plan_required"
        }.getOrDefault(false)
    }

    private fun <T> Response<T>.checked(): T {
        body()?.let { return it }
        val message = when {
            code() == 426 -> "请更新 Clover 后再查看榜单"
            planRequired() -> "当前账号没有查看完整榜单的权限"
            else -> "榜单加载失败（HTTP ${code()}）"
        }
        errorBody()?.close()
        throw IOException(message)
    }

    companion object {
        val instance by lazy {
            RankClient(
                BuildConfig.SHAFT_EVENTS_BASE_URL, "https://pixshaft.com/", BuildConfig.PIXSHAFT_HMAC,
                currentUid = { Settings.loggedInAccount.user?.id ?: -1L },
                deviceId = {
                    val pref = requireGlobalPref()
                    val key = "shaft_auth_device_id"
                    pref.getString(key, null) ?: UUID.randomUUID().toString().also { pref.putString(key, it) }
                },
                clock = SystemClock::elapsedRealtime,
            )
        }
    }
}
