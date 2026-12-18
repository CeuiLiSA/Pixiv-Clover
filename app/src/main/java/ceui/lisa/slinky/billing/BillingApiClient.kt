package ceui.lisa.slinky.billing

import ceui.lisa.slinky.BuildConfig
import ceui.lisa.slinky.network.Util
import ceui.lisa.slinky.network.pixshaftSignature
import kotlinx.coroutines.CancellationException
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.Body
import retrofit2.http.POST
import java.io.IOException
import java.util.concurrent.TimeUnit

internal data class PlanDto(
    val key: String? = null,
    val label: String? = null,
    val multiplier: Int? = null,
    val expiresAt: Long? = null,
    val source: String? = null,
    val owned: String? = null,
    val ownedExpiresAt: Long? = null,
) {
    fun toSnapshot(): PlanSnapshot = PlanSnapshot(
        ownedKey = owned ?: key ?: "free",
        ownedExpiresAt = ownedExpiresAt ?: expiresAt,
        meteredKey = key ?: "free",
        multiplier = multiplier ?: 1,
        source = source,
    )
}

internal data class QuotaRowDto(
    val key: String? = null,
    val scope: String? = null,
    val windowHours: Double? = null,
    val used: Double? = null,
    val max: Double? = null,
    val remaining: Double? = null,
    val resetsAt: Long? = null,
) {
    fun toWindow(): QuotaWindow? {
        val k = key?.takeIf { it.isNotBlank() } ?: return null
        return QuotaWindow(
            key = k,
            scope = scope,
            windowHours = windowHours ?: 0.0,
            used = used ?: 0.0,
            max = max ?: 0.0,
            remaining = remaining,
            resetsAt = resetsAt,
        )
    }
}

internal data class QuotaApiResponse(
    val uid: Long? = null,
    val serverTime: Long? = null,
    val plan: PlanDto? = null,
    val quotas: List<QuotaRowDto>? = null,
)

internal data class VerifyPurchaseResponseBody(
    val ok: Boolean? = null,
    val state: String? = null,
    val alreadyGranted: Boolean? = null,
    val shouldConsume: Boolean? = null,
    val orderId: String? = null,
    val grantedPlan: String? = null,
    val months: Int? = null,
    val sessionReset: Boolean? = null,
    val error: String? = null,
    val detail: String? = null,
    val serverTime: Long? = null,
    val plan: PlanDto? = null,
    val quotas: List<QuotaRowDto>? = null,
)

internal sealed class VerifyPurchaseOutcome {
    data class Fulfilled(
        val orderId: String?,
        val grantedPlan: String,
        val alreadyGranted: Boolean,
        val shouldConsume: Boolean,
        val serverTime: Long?,
        val plan: PlanSnapshot?,
        val quotas: List<QuotaWindow>,
    ) : VerifyPurchaseOutcome()

    data class Pending(val orderId: String?) : VerifyPurchaseOutcome()

    data class Refused(
        val httpCode: Int,
        val error: String,
        val state: String?,
        val detail: String?,
    ) : VerifyPurchaseOutcome()

    data class RetryableError(val httpCode: Int?, val error: String) : VerifyPurchaseOutcome()
}

internal interface BillingApi {
    suspend fun fetchQuota(uid: Long): QuotaApiResponse?
    suspend fun verifyGooglePlayPurchase(
        uid: Long,
        packageName: String,
        productId: String,
        purchaseToken: String,
    ): VerifyPurchaseOutcome
}

internal class BillingApiClient(
    baseUrl: String = DEFAULT_BASE_URL,
    signingKey: String = BuildConfig.PIXSHAFT_HMAC,
) : BillingApi {
    private val configured = signingKey.isNotBlank()

    private val api: PixshaftBillingRetrofitApi = Retrofit.Builder()
        .baseUrl(baseUrl)
        .addConverterFactory(GsonConverterFactory.create(Util.gson))
        .client(
            OkHttpClient.Builder()
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .callTimeout(20, TimeUnit.SECONDS)
                .followRedirects(false)
                .retryOnConnectionFailure(false)
                .addInterceptor(Interceptor { chain ->
                    val request = chain.request()
                    val builder = request.newBuilder()
                        .header("X-Shaft-App-Version", BuildConfig.VERSION_CODE.toString())
                        .header("X-Shaft-Flavor", "clover")
                    val body = request.body()
                    if (body != null && signingKey.isNotBlank()) {
                        builder.header("X-Shaft-Sign", body.pixshaftSignature(signingKey))
                    }
                    chain.proceed(builder.build())
                })
                .build()
        )
        .build()
        .create(PixshaftBillingRetrofitApi::class.java)

    override suspend fun fetchQuota(uid: Long): QuotaApiResponse? {
        if (!configured || uid <= 0L) return null
        val response = api.quota(QuotaBody(uid))
        if (!response.isSuccessful) {
            response.errorBody()?.close()
            throw IOException("Quota HTTP ${response.code()}")
        }
        return response.body()
    }

    override suspend fun verifyGooglePlayPurchase(
        uid: Long,
        packageName: String,
        productId: String,
        purchaseToken: String,
    ): VerifyPurchaseOutcome {
        if (!configured) {
            return VerifyPurchaseOutcome.RetryableError(null, "client_not_configured")
        }
        return try {
            val response = api.verifyGooglePlay(
                VerifyGooglePlayBody(
                    uid = uid,
                    packageName = packageName,
                    productId = productId,
                    purchaseToken = purchaseToken,
                )
            )
            parseVerifyResponse(response, productId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (io: IOException) {
            VerifyPurchaseOutcome.RetryableError(null, io.message ?: "network_error")
        } catch (err: Exception) {
            VerifyPurchaseOutcome.RetryableError(null, err.message ?: "unexpected_error")
        }
    }

    private fun parseVerifyResponse(
        response: Response<VerifyPurchaseResponseBody>,
        fallbackProductId: String,
    ): VerifyPurchaseOutcome {
        val code = response.code()
        val body = if (response.isSuccessful) {
            response.body()
        } else {
            runCatching {
                response.errorBody()?.use { err ->
                    Util.gson.fromJson(err.charStream(), VerifyPurchaseResponseBody::class.java)
                }
            }.getOrNull()
        }
        if (code == 200 && body?.ok == true) {
            val granted = body.grantedPlan
                ?: CloverProduct.fromProductId(fallbackProductId)?.tier?.planKey
                ?: "pro"
            return VerifyPurchaseOutcome.Fulfilled(
                orderId = body.orderId,
                grantedPlan = granted,
                alreadyGranted = body.alreadyGranted == true,
                shouldConsume = body.shouldConsume != false,
                serverTime = body.serverTime,
                plan = body.plan?.toSnapshot(),
                quotas = body.quotas.orEmpty().mapNotNull { it.toWindow() },
            )
        }
        if (code == 202 || body?.error == "purchase_pending" || body?.state == "pending") {
            return VerifyPurchaseOutcome.Pending(orderId = body?.orderId)
        }
        val errCode = body?.error ?: "http_$code"
        if (code >= 500 || code == 429 || errCode == "google_unavailable" || errCode == "grant_failed") {
            return VerifyPurchaseOutcome.RetryableError(code, errCode)
        }
        return VerifyPurchaseOutcome.Refused(
            httpCode = code,
            error = errCode,
            state = body?.state,
            detail = body?.detail,
        )
    }

    private interface PixshaftBillingRetrofitApi {
        @POST("/v1/account/nana7mi/quota")
        suspend fun quota(@Body body: QuotaBody): Response<QuotaApiResponse>

        @POST("/v1/billing/google-play/verify")
        suspend fun verifyGooglePlay(
            @Body body: VerifyGooglePlayBody,
        ): Response<VerifyPurchaseResponseBody>
    }

    private data class QuotaBody(val uid: Long)

    private data class VerifyGooglePlayBody(
        val uid: Long,
        val packageName: String,
        val productId: String,
        val purchaseToken: String,
    )

    companion object {
        const val DEFAULT_BASE_URL = "https://pixshaft.com/"
        val instance: BillingApiClient by lazy { BillingApiClient() }
    }
}
