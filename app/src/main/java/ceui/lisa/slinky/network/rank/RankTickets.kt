package ceui.lisa.slinky.network.rank

import ceui.lisa.slinky.network.Util
import ceui.lisa.slinky.network.pixshaftSignature
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType
import okhttp3.RequestBody
import okio.ByteString
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.Headers
import retrofit2.http.POST
import retrofit2.http.Query
import java.io.IOException
import java.util.UUID

internal interface RankAuthApi {
    // Shaft signs the UID itself for config, and the exact JSON body for session creation.
    @Headers("X-Shaft-Flavor: clover")
    @GET("v1/config")
    suspend fun config(@Query("uid") uid: Long, @Header("X-Shaft-Sign") signature: String): Config

    @POST("v1/auth/session")
    suspend fun session(@Header("X-Shaft-Sign") signature: String, @Body body: RequestBody): Session

    @POST("v1/auth/token")
    suspend fun refresh(@Header("Idempotency-Key") attempt: String, @Body body: Refresh): Response<Session>

    @Headers("X-Pixshaft-Auth-Version: 2")
    @GET("v1/entitlement/rank-ticket")
    suspend fun ticket(@Header("Authorization") bearer: String): Response<Ticket>

    class Config(val uid: Long, val rankGateEnabled: Boolean?, val plan: Plan?, val serverTime: Long?)
    class Plan(val owned: String?, val ownedExpiresAt: Long?)
    class Refresh(val refresh_token: String, val device_id: String, val grant_type: String = "refresh_token")
    class Session(val uid: Long, val token_type: String?, val access_token: String?, val refresh_token: String?)
    class Ticket(val tier: String?, val ticket: String?, val ttlSec: Long?, val expiresAt: Long?)
}

internal class RankAccess(val ticket: String? = null, val previewOnly: Boolean = false)

private data class RankPlan(val tier: RankTier, val gated: Boolean, val expiresAt: Long?) {
    fun permits(required: RankTier) = !gated || tier >= required
}

/**
 * Session and ticket are memory-only, scoped to one Clover account. The bearer goes only
 * to the HTTPS ticket issuer. Neither backend receives a Pixiv OAuth credential.
 */
internal class RankTickets(
    private val api: RankAuthApi,
    private val key: String,
    private val deviceId: () -> String,
    private val currentUid: () -> Long,
    private val now: () -> Long,
) {
    private val mutex = Mutex()
    private var owner = 0L
    private var session: RankAuthApi.Session? = null
    private var attempt: String? = null
    private var cached: RankAuthApi.Ticket? = null
    private var expires = 0L
    private var refreshAfter = 0L
    private var plan: RankPlan? = null
    private var checkPlanAfter = 0L
    private var renewAfter = 0L

    suspend fun get(uid: Long, tier: RankTier, rejected: String? = null): RankAccess {
        if (tier == RankTier.FREE || uid <= 0 || key.isBlank()) return RankAccess()
        return mutex.withLock {
            check(currentUid() == uid)
            if (owner != uid) {
                owner = uid
                session = null
                attempt = null
                cached = null
                refreshAfter = 0
                plan = null
                checkPlanAfter = 0
                renewAfter = 0
            }
            val start = now()
            if (start >= checkPlanAfter) refreshPlan(uid, start)
            check(currentUid() == uid)
            if (plan?.permits(tier) == false) return@withLock RankAccess(previewOnly = true)
            if (rejected != null && rejected == cached?.ticket) {
                cached = null
                if (start < renewAfter) {
                    refreshAfter = renewAfter
                    return@withLock RankAccess()
                }
                renewAfter = start + 10_000L
                refreshAfter = 0
            }
            if (start >= refreshAfter) {
                try {
                    val ticket = fetch(uid)
                    if (currentUid() != uid) {
                        session = null
                        cached = null
                        return@withLock RankAccess()
                    }
                    cached = ticket.takeUnless { rejected != null && it.ticket == rejected }
                    val ttl = ticket.ttlSec?.takeIf { it > 0 }?.times(1000)
                        ?: ticket.expiresAt?.minus(System.currentTimeMillis()) ?: 600_000L
                    expires = start + ttl
                    refreshAfter = if (cached == null) renewAfter
                        else if (ticket.ticket.isNullOrBlank()) now() + 300_000L
                        else (expires - 300_000L).coerceAtLeast(start + 60_000L).coerceAtMost(expires)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // The first-party endpoint can still serve a preview without a ticket.
                    refreshAfter = now() + 30_000L
                }
            }
            val value = cached?.takeIf {
                currentUid() == uid && now() < expires &&
                    (it.tier == "max" || (it.tier == "pro" && tier == RankTier.PRO))
            }?.ticket?.takeIf { it.isNotBlank() && it != rejected }
            RankAccess(value)
        }
    }

    suspend fun discard(uid: Long, rejected: String) = mutex.withLock {
        if (owner == uid && cached?.ticket == rejected) {
            cached = null
            refreshAfter = now() + 10_000L
        }
    }

    /** Force next rank request for [uid] to re-check plan and mint a fresh entitlement ticket. */
    suspend fun invalidatePlan(uid: Long) = mutex.withLock {
        if (owner == uid || uid <= 0L) {
            plan = null
            cached = null
            checkPlanAfter = 0L
            refreshAfter = 0L
            renewAfter = 0L
        }
    }

    // Clover has no subscription listener. Recheck on demand, never sharing a decision across
    // accounts or keeping it past the subscription deadline. A trial quota is not an owned plan.
    private suspend fun refreshPlan(uid: Long, start: Long) {
        val config = try {
            api.config(uid, ByteString.encodeUtf8(uid.toString()).pixshaftSignature(key))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A config outage must not discard an otherwise valid ticket.
            checkPlanAfter = now() + 30_000L
            return
        }
        check(currentUid() == uid && config.uid == uid)
        // The config service also returns plan=null on a temporary plan lookup failure.
        if (config.plan == null && config.rankGateEnabled == true && plan?.gated == true &&
            cached?.ticket != null && start < expires
        ) {
            checkPlanAfter = minOf(start + 30_000L, expires)
            return
        }
        val remaining = config.plan?.ownedExpiresAt?.minus(config.serverTime ?: System.currentTimeMillis())
        val owned = when (config.plan?.owned) {
            "max" -> RankTier.MAX
            "pro" -> RankTier.PRO
            else -> RankTier.FREE
        }
        val active = if (remaining != null && remaining <= 0) RankTier.FREE else owned
        val updated = RankPlan(active, config.rankGateEnabled == true, config.plan?.ownedExpiresAt)
        if (updated != plan) {
            plan = updated
            cached = null
            refreshAfter = 0
            renewAfter = 0
        }
        checkPlanAfter = start + (remaining?.takeIf { it > 0 } ?: 60_000L).coerceAtMost(60_000L)
    }

    private suspend fun fetch(uid: Long): RankAuthApi.Ticket {
        val device = deviceId()
        if (session == null) {
            val json = Util.gson.toJson(mapOf("grant_type" to "app_hmac", "uid" to uid, "device_id" to device))
            val body = RequestBody.create(MediaType.get("application/json; charset=utf-8"), json)
            session = api.session(body.pixshaftSignature(key), body).validated(uid)
        }
        val first = issue(uid)
        if (first.code() != 401) return first.requiredBody()
        first.errorBody()?.close()
        check(currentUid() == uid)
        val id = attempt ?: UUID.randomUUID().toString().also { attempt = it }
        val rotated = api.refresh(id, RankAuthApi.Refresh(requireNotNull(session?.refresh_token), device))
        if (rotated.code() == 401 || rotated.code() == 403) {
            session = null
            attempt = null
        }
        session = rotated.requiredBody().validated(uid)
        attempt = null
        return issue(uid).requiredBody()
    }

    private suspend fun issue(uid: Long): Response<RankAuthApi.Ticket> {
        check(uid == currentUid())
        return api.ticket("Bearer ${requireNotNull(session?.access_token)}")
    }

    private fun RankAuthApi.Session.validated(expected: Long) = apply {
        check(uid == expected && token_type == "Bearer" &&
            access_token?.startsWith("ps_at_") == true && refresh_token?.startsWith("ps_rt_") == true)
    }

    private fun <T> Response<T>.requiredBody(): T {
        errorBody()?.close()
        return body() ?: throw IOException("Shaft HTTP ${code()}")
    }
}
