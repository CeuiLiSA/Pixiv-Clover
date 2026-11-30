package ceui.lisa.slinky.network.search

import ceui.lisa.slinky.network.Util
import ceui.pixiv.nana7mi.session.AcquireResult
import ceui.pixiv.nana7mi.session.BorrowSource
import ceui.pixiv.nana7mi.session.BorrowedAccount
import ceui.pixiv.nana7mi.session.DispatchRequest
import ceui.pixiv.nana7mi.session.RateLimitInfo
import ceui.pixiv.nana7mi.session.SearchCacheKind
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okio.Buffer
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.Query
import timber.log.Timber
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal data class LoanAccount(
    val access_token: String?,
    val refresh_token: String?,
    val expires_in: Int?,
    val user: LoanUser,
) {
    override fun toString(): String = "LoanAccount(uid=${user.id})"
}

internal data class LoanUser(val id: Long, val is_premium: Boolean?)

internal data class BorrowConfig(
    val uid: Long?,
    val nana7miSearchEnabled: Boolean?,
    val nana7miRequestIdEnabled: Boolean?,
    val nana7miSourceEnabled: Boolean?,
    val nana7miSearchCacheBypassEnabled: Boolean? = null,
)

internal data class SearchCacheStoreResponse(
    val stored: Boolean?,
    val reason: String? = null,
)

internal class PixshaftBorrowClient(baseUrl: String, signingKey: String) {
    private val api = Retrofit.Builder()
        .baseUrl(baseUrl)
        .addConverterFactory(GsonConverterFactory.create(Util.gson))
        .client(OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .followRedirects(false)
            .retryOnConnectionFailure(false)
            .addInterceptor(Interceptor { chain ->
                val request = chain.request()
                val body = request.body() ?: return@Interceptor chain.proceed(request)
                val buffer = Buffer()
                body.writeTo(buffer)
                val mac = Mac.getInstance("HmacSHA256")
                mac.init(SecretKeySpec(signingKey.toByteArray(Charsets.UTF_8), "HmacSHA256"))
                val signature = mac.doFinal(buffer.readByteArray()).toHex()
                chain.proceed(request.newBuilder().header("X-Shaft-Sign", signature).build())
            })
            .build())
        .build()
        .create(PixshaftSearchApi::class.java)

    suspend fun config(uid: Long): BorrowConfig = api.config(uid)

    suspend fun dispatch(
        request: DispatchRequest,
        includeSourceInBody: Boolean,
    ): AcquireResult<LoanAccount> = try {
        val source = request.source
        val response = api.dispatch(
            DispatchBody(
                request.requesterUid,
                request.requestId,
                source.id.takeIf { includeSourceInBody },
                source.app.takeIf { includeSourceInBody },
            ),
            source.id,
            source.app,
        )
        when (response.code()) {
            404 -> {
                response.errorBody()?.close()
                AcquireResult.NoAccount
            }
            429 -> AcquireResult.RateLimited(parseRateLimit(response))
            else -> if (response.isSuccessful) {
                response.body()?.toAccount() ?: AcquireResult.InvalidResponse()
            } else {
                response.errorBody()?.close()
                AcquireResult.HttpFailure(response.code())
            }
        }
    } catch (ce: CancellationException) {
        throw ce
    } catch (io: IOException) {
        AcquireResult.NetworkFailure(io)
    } catch (error: Exception) {
        AcquireResult.InvalidResponse(error)
    }

    suspend fun reportOnline(uid: Long, account: LoanAccount): Boolean =
        api.reportOnline(OnlineBody(uid, account)).let { it.ok && it.uid == uid }

    suspend fun reportInvalid(uid: Long, refreshTokenHash: String): Boolean =
        api.reportInvalid(InvalidBody(uid, refreshTokenHash)).let { it.ok && it.uid == uid }

    suspend fun lookupCache(
        query: SearchCacheLookup,
        source: BorrowSource,
        bypassCache: Boolean = false,
    ): SearchCacheResponse? {
        val response = if (bypassCache) {
            api.bypassCache(query, source.id, source.app)
        } else {
            api.lookupCache(query, source.id, source.app)
        }
        if (!response.isSuccessful) {
            response.errorBody()?.close()
            Timber.d(
                "Search cache %s returned HTTP %d",
                if (bypassCache) "bypass" else "lookup",
                response.code(),
            )
            return null
        }
        return response.body()
    }

    suspend fun storeCache(
        uid: Long,
        kind: SearchCacheKind,
        key: String,
        token: String,
        page: JsonObject,
    ): SearchCacheStoreResponse? {
        val response = api.storeCache(SearchCacheStore(uid, kind.wire, key, token, page))
        if (!response.isSuccessful) {
            response.errorBody()?.close()
            Timber.d("Search cache store returned HTTP %d", response.code())
            return null
        }
        return response.body()
    }

    private fun parseRateLimit(response: Response<DispatchResponse>): RateLimitInfo {
        val body = try {
            response.errorBody()?.use { Util.gson.fromJson(it.charStream(), RateLimitBody::class.java) }
        } catch (_: Exception) {
            null
        }
        return RateLimitInfo.create {
            retryAfterSeconds = body?.retryAfterSeconds ?: response.headers()["Retry-After"]?.toLongOrNull()
            scope = body?.scope
            resetsAtMs = body?.quotas?.firstOrNull { it.scope == body.scope }?.resetsAt
            serverTimeMs = body?.serverTime
        }
    }

    private interface PixshaftSearchApi {
        @GET("/v1/config")
        suspend fun config(@Query("uid") uid: Long): BorrowConfig

        @POST("/v1/account/nana7mi")
        suspend fun dispatch(
            @Body body: DispatchBody,
            @Header(BorrowSource.HEADER_SOURCE) source: String,
            @Header(BorrowSource.HEADER_APP) app: String,
        ): Response<DispatchResponse>

        @POST("/v1/account/online")
        suspend fun reportOnline(@Body body: OnlineBody): ReportAck

        @POST("/v1/account/nana7mi/invalid")
        suspend fun reportInvalid(@Body body: InvalidBody): ReportAck

        @POST("/v1/account/nana7mi/search-cache/lookup")
        suspend fun lookupCache(
            @Body body: SearchCacheLookup,
            @Header(BorrowSource.HEADER_SOURCE) source: String,
            @Header(BorrowSource.HEADER_APP) app: String,
        ): Response<SearchCacheResponse>

        @POST("/v1/account/nana7mi/search-cache/bypass")
        suspend fun bypassCache(
            @Body body: SearchCacheLookup,
            @Header(BorrowSource.HEADER_SOURCE) source: String,
            @Header(BorrowSource.HEADER_APP) app: String,
        ): Response<SearchCacheResponse>

        @POST("/v1/account/nana7mi/search-cache/store")
        suspend fun storeCache(@Body body: SearchCacheStore): Response<SearchCacheStoreResponse>
    }

    private data class DispatchBody(val uid: Long, val requestId: String?, val source: String?, val app: String?)
    private data class OnlineBody(val uid: Long, val account: LoanAccount)
    private data class InvalidBody(val uid: Long, val refreshTokenHash: String)
    private data class SearchCacheStore(
        val uid: Long,
        val kind: String,
        val key: String,
        val storeToken: String,
        val page: JsonObject,
    )
    private data class ReportAck(val ok: Boolean, val uid: Long?)
    private data class RateLimitBody(
        val retryAfterSeconds: Long?,
        val scope: String?,
        val quotas: List<Quota>?,
        val serverTime: Long?,
    )
    private data class Quota(val scope: String?, val resetsAt: Long?)

    private data class DispatchResponse(
        val uid: Long?,
        val account: LoanAccount?,
        val updatedAt: Long?,
        val expiresAt: Long?,
        val expired: Boolean?,
    ) {
        fun toAccount(): AcquireResult<LoanAccount> {
            val id = uid?.takeIf { it > 0 } ?: return AcquireResult.InvalidResponse()
            val payload = account ?: return AcquireResult.InvalidResponse()
            val access = payload.access_token?.takeIf { it.isNotBlank() } ?: return AcquireResult.InvalidResponse()
            val refresh = payload.refresh_token?.takeIf { it.isNotBlank() } ?: return AcquireResult.InvalidResponse()
            if (payload.user.id != id || updatedAt == null || updatedAt <= 0 ||
                expiresAt == null || expiresAt < updatedAt || expired == null
            ) {
                return AcquireResult.InvalidResponse()
            }
            if (payload.user.is_premium == false) return AcquireResult.NotPremium(id, payload)
            return AcquireResult.Success(BorrowedAccount.create(payload) {
                uid = id
                accessToken = access
                refreshToken = refresh
                updatedAtMs = updatedAt
                expiresAtMs = expiresAt
                this.expired = this@DispatchResponse.expired
                isPremium = payload.user.is_premium
            })
        }
    }
}

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(Locale.ROOT, it) }
