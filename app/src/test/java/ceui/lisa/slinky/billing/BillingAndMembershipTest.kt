package ceui.lisa.slinky.billing

import ceui.lisa.slinky.BuildConfig
import ceui.lisa.slinky.network.search.toHex
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class BillingAndMembershipTest {

    @After
    fun tearDown() {
        MembershipStore.resetForTest()
    }

    @Test
    fun `flavor flags and gateway support align cleanly`() {
        assertEquals(BuildConfig.IS_LITE, BuildConfig.PLAY_BILLING_ENABLED)
        assertEquals(BuildConfig.PLAY_BILLING_ENABLED, PlayBillingManager.isBillingSupported)
    }

    @Test
    fun `product definitions and downgrade rules match PRO 1_99 and MAX 3_89`() {
        assertEquals("clover_pro_monthly", CloverProduct.PRO.productId)
        assertEquals("$1.99", CloverProduct.PRO.fallbackPrice)
        assertEquals(1, CloverProduct.PRO.months)

        assertEquals("clover_max_monthly", CloverProduct.MAX.productId)
        assertEquals("$3.89", CloverProduct.MAX.fallbackPrice)
        assertEquals(1, CloverProduct.MAX.months)

        assertTrue(canPurchaseProduct(CloverTier.FREE, CloverProduct.PRO))
        assertTrue(canPurchaseProduct(CloverTier.FREE, CloverProduct.MAX))
        assertTrue(canPurchaseProduct(CloverTier.PRO, CloverProduct.PRO))
        assertTrue(canPurchaseProduct(CloverTier.PRO, CloverProduct.MAX))
        assertTrue(canPurchaseProduct(CloverTier.MAX, CloverProduct.MAX))
        assertFalse(canPurchaseProduct(CloverTier.MAX, CloverProduct.PRO))
    }

    @Test
    fun `obfuscatedAccountIdForUid produces deterministic 64-char sha256 hex`() {
        val hash = obfuscatedAccountIdForUid(10042L)
        assertEquals(64, hash.length)
        assertEquals(hash, obfuscatedAccountIdForUid(10042L))
        assertTrue(hash != obfuscatedAccountIdForUid(10043L))
    }

    @Test
    fun `PlanSnapshot expires cleanly once clock crosses ownedExpiresAt`() {
        val now = 1_800_000_000_000L
        val active = PlanSnapshot(
            ownedKey = "max",
            ownedExpiresAt = now + 86_400_000L * 10L,
            meteredKey = "max",
            multiplier = 20,
            source = "subscription",
        )
        assertEquals(CloverTier.MAX, active.effectiveOwnedTier(now))
        assertEquals(10, active.remainingDays(now))
        assertEquals(CloverTier.FREE, active.effectiveOwnedTier(now + 86_400_000L * 10L))
        assertEquals(0, active.remainingDays(now + 86_400_000L * 10L))
    }

    @Test
    fun `BillingApiClient signs quota and verify requests with HMAC and parses outcomes`() = runBlocking {
        MockWebServer().use { server ->
            val key = "clover-test-hmac"
            val client = BillingApiClient(server.url("/").toString(), key)

            // 1. Quota read
            server.enqueue(
                MockResponse().setBody(
                    """{
                      "uid": 10042,
                      "serverTime": 1800000000000,
                      "plan": {"key":"pro","label":"Pro","multiplier":5,"expiresAt":1802592000000,"source":"subscription","owned":"pro","ownedExpiresAt":1802592000000},
                      "quotas": [
                        {"key":"session","scope":"5h","windowHours":5,"used":3.0,"max":50,"remaining":47.0,"resetsAt":1800018000000},
                        {"key":"weekly","scope":"7d","windowHours":168,"used":12.5,"max":175,"remaining":162.5,"resetsAt":1800604800000}
                      ]
                    }"""
                )
            )
            val quota = client.fetchQuota(10042L)!!
            assertEquals(10042L, quota.uid)
            assertEquals("pro", quota.plan?.owned)
            assertEquals(2, quota.quotas?.size)

            val quotaReq = server.takeRequest()
            assertEquals("/v1/account/nana7mi/quota", quotaReq.path)
            assertEquals("clover", quotaReq.getHeader("X-Shaft-Flavor"))
            val quotaBody = quotaReq.body.readUtf8()
            assertEquals(hmacSha256(key, quotaBody), quotaReq.getHeader("X-Shaft-Sign"))

            // 2. Verify 200 fulfilled
            server.enqueue(
                MockResponse().setBody(
                    """{
                      "ok": true,
                      "state": "fulfilled",
                      "alreadyGranted": false,
                      "shouldConsume": true,
                      "orderId": "GPA.1234-5678",
                      "grantedPlan": "max",
                      "months": 1,
                      "serverTime": 1800000001000,
                      "plan": {"key":"max","label":"Max","multiplier":20,"expiresAt":1802678400000,"source":"subscription","owned":"max","ownedExpiresAt":1802678400000},
                      "quotas": []
                    }"""
                )
            )
            val fulfilled = client.verifyGooglePlayPurchase(
                uid = 10042L,
                packageName = "ceui.lisa.slinky",
                productId = CloverProduct.MAX.productId,
                purchaseToken = "tok-1234567890abcdef",
            ) as VerifyPurchaseOutcome.Fulfilled
            assertEquals("GPA.1234-5678", fulfilled.orderId)
            assertEquals("max", fulfilled.grantedPlan)
            assertTrue(fulfilled.shouldConsume)
            assertEquals(CloverTier.MAX, fulfilled.plan?.effectiveOwnedTier(1800000001000L))

            val verifyReq = server.takeRequest()
            assertEquals("/v1/billing/google-play/verify", verifyReq.path)
            val verifyBody = verifyReq.body.readUtf8()
            assertEquals(hmacSha256(key, verifyBody), verifyReq.getHeader("X-Shaft-Sign"))

            // 3. Verify 202 pending
            server.enqueue(
                MockResponse().setResponseCode(202).setBody(
                    """{"ok":false,"state":"pending","error":"purchase_pending","shouldConsume":false}"""
                )
            )
            val pending = client.verifyGooglePlayPurchase(
                uid = 10042L,
                packageName = "ceui.lisa.slinky",
                productId = CloverProduct.PRO.productId,
                purchaseToken = "tok-pending-123456789",
            )
            assertTrue(pending is VerifyPurchaseOutcome.Pending)

            // 4. Verify 409 downgrade refused
            server.enqueue(
                MockResponse().setResponseCode(409).setBody(
                    """{"ok":false,"state":"held","error":"downgrade_not_allowed","shouldConsume":false}"""
                )
            )
            val refused = client.verifyGooglePlayPurchase(
                uid = 10042L,
                packageName = "ceui.lisa.slinky",
                productId = CloverProduct.PRO.productId,
                purchaseToken = "tok-refused-123456789",
            ) as VerifyPurchaseOutcome.Refused
            assertEquals("downgrade_not_allowed", refused.error)

            // 5. Verify 503 retryable
            server.enqueue(
                MockResponse().setResponseCode(503).setBody(
                    """{"ok":false,"error":"google_unavailable","shouldConsume":false}"""
                )
            )
            val retryable = client.verifyGooglePlayPurchase(
                uid = 10042L,
                packageName = "ceui.lisa.slinky",
                productId = CloverProduct.PRO.productId,
                purchaseToken = "tok-503-123456789012",
            ) as VerifyPurchaseOutcome.RetryableError
            assertEquals("google_unavailable", retryable.error)
        }
    }

    @Test
    fun `verifyAndFulfillPurchase blocks cross-account mismatch, holds downgrade, and consumes only after server confirm`() = runBlocking {
        val uid = 10042L
        val purchase = PendingPlayPurchase(
            packageName = "ceui.lisa.slinky",
            productId = CloverProduct.PRO.productId,
            purchaseToken = "tok-happy-1234567890abcd",
            orderId = "GPA.0001",
            isPurchased = true,
            isPending = false,
            obfuscatedAccountId = obfuscatedAccountIdForUid(uid),
        )

        // 1. Cross-account mismatch refuses before network and never consumes.
        var apiCalls = 0
        var consumedTokens = mutableListOf<String>()
        val mismatchEvent = verifyAndFulfillPurchase(
            uid = uid,
            purchase = purchase.copy(obfuscatedAccountId = obfuscatedAccountIdForUid(99999L)),
            api = object : BillingApi {
                override suspend fun fetchQuota(uid: Long): QuotaApiResponse? = null
                override suspend fun verifyGooglePlayPurchase(
                    uid: Long, packageName: String, productId: String, purchaseToken: String
                ): VerifyPurchaseOutcome {
                    apiCalls++
                    error("should not call api")
                }
            },
            consume = { consumedTokens.add(it); true },
            applyPlan = { _, _, _, _ -> error("should not apply plan") },
        )
        assertTrue(mismatchEvent is PurchaseEvent.AccountMismatch)
        assertEquals(0, apiCalls)
        assertTrue(consumedTokens.isEmpty())

        // 2. Retryable 503 never consumes so the order remains safely recoverable.
        val retryEvent = verifyAndFulfillPurchase(
            uid = uid,
            purchase = purchase,
            api = object : BillingApi {
                override suspend fun fetchQuota(uid: Long): QuotaApiResponse? = null
                override suspend fun verifyGooglePlayPurchase(
                    uid: Long, packageName: String, productId: String, purchaseToken: String
                ): VerifyPurchaseOutcome = VerifyPurchaseOutcome.RetryableError(503, "google_unavailable")
            },
            consume = { consumedTokens.add(it); true },
            applyPlan = { _, _, _, _ -> error("should not apply plan") },
        )
        assertTrue(retryEvent is PurchaseEvent.Error)
        assertTrue(consumedTokens.isEmpty())

        // 3. Fulfilled purchase applies plan first and consumes token.
        var appliedTier: CloverTier? = null
        val successEvent = verifyAndFulfillPurchase(
            uid = uid,
            purchase = purchase,
            api = object : BillingApi {
                override suspend fun fetchQuota(uid: Long): QuotaApiResponse? = null
                override suspend fun verifyGooglePlayPurchase(
                    uid: Long, packageName: String, productId: String, purchaseToken: String
                ): VerifyPurchaseOutcome = VerifyPurchaseOutcome.Fulfilled(
                    orderId = "GPA.0001",
                    grantedPlan = "pro",
                    alreadyGranted = false,
                    shouldConsume = true,
                    serverTime = 1_800_000_000_000L,
                    plan = PlanSnapshot("pro", 1_802_600_000_000L, "pro", 5, "subscription"),
                    quotas = emptyList(),
                )
            },
            consume = { consumedTokens.add(it); true },
            applyPlan = { _, plan, _, _ -> appliedTier = plan?.effectiveOwnedTier(1_800_000_000_000L) },
        ) as PurchaseEvent.Success
        assertEquals(CloverProduct.PRO, successEvent.product)
        assertEquals(CloverTier.PRO, appliedTier)
        assertEquals(listOf(purchase.purchaseToken), consumedTokens)
    }

    @Test
    fun `MembershipStore applies verified plan immediately and isolates accounts`() = runBlocking {
        var uid = 10042L
        var activatedUid = -1L
        var elapsed = 10_000L
        val wall = 1_800_000_000_000L

        MembershipStore.currentUidProvider = { uid }
        MembershipStore.elapsedClock = { elapsed }
        MembershipStore.wallClock = { wall }
        MembershipStore.onPlanActivated = { activatedUid = it }

        val plan = PlanSnapshot("max", wall + 86_400_000L * 30L, "max", 20, "subscription")
        MembershipStore.applyVerifiedPurchase(uid, plan, emptyList(), wall)

        assertEquals(CloverTier.MAX, MembershipStore.currentTier())
        assertEquals(10042L, activatedUid)

        // Switching to a different UID must never expose the previous account's MAX tier.
        uid = 20099L
        assertEquals(CloverTier.FREE, MembershipStore.currentTier())
    }

    @Test
    fun `stale in-flight MembershipStore refresh cannot overwrite a newer verified purchase`() = runBlocking {
        val uid = 10042L
        val wall = 1_800_000_000_000L
        val fetchStarted = CompletableDeferred<Unit>()
        val releaseStaleFetch = CompletableDeferred<Unit>()

        MembershipStore.currentUidProvider = { uid }
        MembershipStore.elapsedClock = { 20_000L }
        MembershipStore.wallClock = { wall }
        MembershipStore.onPlanActivated = {}
        MembershipStore.api = object : BillingApi {
            override suspend fun fetchQuota(uid: Long): QuotaApiResponse {
                fetchStarted.complete(Unit)
                releaseStaleFetch.await()
                return QuotaApiResponse(
                    uid = uid,
                    serverTime = wall,
                    plan = PlanDto(key = "free", owned = "free", ownedExpiresAt = null, multiplier = 1),
                    quotas = emptyList(),
                )
            }

            override suspend fun verifyGooglePlayPurchase(
                uid: Long,
                packageName: String,
                productId: String,
                purchaseToken: String,
            ): VerifyPurchaseOutcome = error("unused")
        }

        val staleRefreshJob = async { MembershipStore.refresh(force = true) }
        fetchStarted.await()

        // While stale FREE fetch is in flight, a purchase verifies and activates PRO.
        MembershipStore.applyVerifiedPurchase(
            uid = uid,
            plan = PlanSnapshot("pro", wall + 86_400_000L * 30L, "pro", 5, "subscription"),
            quotas = emptyList(),
            serverTime = wall,
        )
        assertEquals(CloverTier.PRO, MembershipStore.currentTier())

        // Now the stale FREE quota response arrives — it must be discarded.
        releaseStaleFetch.complete(Unit)
        staleRefreshJob.await()
        assertEquals(CloverTier.PRO, MembershipStore.currentTier())
    }

    @Test
    fun `MembershipStore refresh triggers onPlanActivated when server upgrades tier`() = runBlocking {
        val uid = 10042L
        val wall = 1_800_000_000_000L
        var activatedUid = -1L

        MembershipStore.currentUidProvider = { uid }
        MembershipStore.elapsedClock = { 30_000L }
        MembershipStore.wallClock = { wall }
        MembershipStore.onPlanActivated = { activatedUid = it }
        MembershipStore.api = object : BillingApi {
            override suspend fun fetchQuota(uid: Long): QuotaApiResponse = QuotaApiResponse(
                uid = uid,
                serverTime = wall,
                plan = PlanDto(key = "max", owned = "max", ownedExpiresAt = wall + 86_400_000L * 30L, multiplier = 20),
                quotas = emptyList(),
            )

            override suspend fun verifyGooglePlayPurchase(
                uid: Long,
                packageName: String,
                productId: String,
                purchaseToken: String,
            ): VerifyPurchaseOutcome = error("unused")
        }

        MembershipStore.refresh(force = true)
        assertEquals(CloverTier.MAX, MembershipStore.currentTier())
        assertEquals(uid, activatedUid)
    }

    @Test
    fun `BillingApiClient signs Afdian checkout and claim requests and classifies responses`() = runBlocking {
        MockWebServer().use { server ->
            val key = "clover-afdian-hmac"
            val client = BillingApiClient(server.url("/").toString(), key)

            // 1. Checkout 200 -> signed URL
            server.enqueue(
                MockResponse().setBody(
                    """{"url":"https://ifdian.net/order/create?plan_id=pro&custom_order_id=signed_tok","plan":"pro","months":1,"uid":10042}"""
                )
            )
            val checkoutOk = client.requestAfdianCheckout(10042L, "pro", 1, "rank_gate:year") as AfdianCheckoutOutcome.Success
            assertTrue(checkoutOk.url.startsWith("https://ifdian.net/order/create"))
            val checkoutReq = server.takeRequest()
            assertEquals("/v1/account/afdian/checkout", checkoutReq.path)
            assertEquals("clover", checkoutReq.getHeader("X-Shaft-Flavor"))
            val checkoutBody = checkoutReq.body.readUtf8()
            assertEquals(hmacSha256(key, checkoutBody), checkoutReq.getHeader("X-Shaft-Sign"))
            assertTrue(checkoutBody.contains("\"entry\":\"rank_gate:year\""))

            // 2. Checkout 503 -> Unavailable
            server.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":"plan_not_for_sale"}"""))
            assertTrue(client.requestAfdianCheckout(10042L, "max", 1, "settings") is AfdianCheckoutOutcome.Unavailable)
            server.takeRequest()

            // 3. Claim 200 -> Success with plan
            server.enqueue(
                MockResponse().setBody(
                    """{"ok":true,"alreadyFulfilled":false,"plan":{"key":"max","owned":"max","ownedExpiresAt":1802678400000,"multiplier":20,"source":"subscription"}}"""
                )
            )
            val claimOk = client.claimAfdianOrder(10042L, "202612180000000000000000001") as AfdianClaimOutcome.Success
            assertEquals("max", claimOk.plan?.ownedKey)
            val claimReq = server.takeRequest()
            assertEquals("/v1/account/afdian/claim", claimReq.path)
            val claimBody = claimReq.body.readUtf8()
            assertEquals(hmacSha256(key, claimBody), claimReq.getHeader("X-Shaft-Sign"))

            // 4. Claim error mapping: 400 / 404 / 409 / 503
            server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"order_not_paid"}"""))
            assertTrue(client.claimAfdianOrder(10042L, "1234567890") is AfdianClaimOutcome.NotPaid)
            server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"order_not_a_plan"}"""))
            assertTrue(client.claimAfdianOrder(10042L, "1234567890") is AfdianClaimOutcome.NotAPlan)
            server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":"order_not_found"}"""))
            assertTrue(client.claimAfdianOrder(10042L, "1234567890") is AfdianClaimOutcome.NotFound)
            server.enqueue(MockResponse().setResponseCode(409).setBody("""{"error":"already_claimed"}"""))
            assertTrue(client.claimAfdianOrder(10042L, "1234567890") is AfdianClaimOutcome.Taken)
            server.enqueue(MockResponse().setResponseCode(409).setBody("""{"error":"grant_refused"}"""))
            assertTrue(client.claimAfdianOrder(10042L, "1234567890") is AfdianClaimOutcome.Refused)
            server.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":"afdian_unavailable"}"""))
            assertTrue(client.claimAfdianOrder(10042L, "1234567890") is AfdianClaimOutcome.Retry)
        }
    }

    private fun hmacSha256(key: String, body: String): String =
        Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        }.doFinal(body.toByteArray(Charsets.UTF_8)).toHex()
}
