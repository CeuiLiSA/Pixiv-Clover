package ceui.lisa.slinky.network.search

import ceui.lisa.slinky.network.Client
import ceui.lisa.slinky.network.HeaderInterceptor
import ceui.lisa.slinky.network.Util
import ceui.lisa.slinky.network.api.OAuthAPI
import ceui.pixiv.nana7mi.session.AcquireResult
import ceui.pixiv.nana7mi.session.BorrowSource
import ceui.pixiv.nana7mi.session.DispatchRequest
import ceui.pixiv.nana7mi.session.TokenRefreshOutcome
import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.net.URLDecoder
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class PixshaftBorrowClientTest {
    @Test
    fun `dispatch signs the serialized body and identifies Clover as the source`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(
                """{"uid":23,"updatedAt":1000,"expiresAt":60000,"expired":false,"account":
                    {"access_token":"test-access","refresh_token":"test-refresh","user":{"id":23,"is_premium":true}}}""",
            ))
            val key = "mock-service-key"
            val client = PixshaftBorrowClient(server.url("/").toString(), key)
            val request = DispatchRequest.create {
                requesterUid = 12
                requestId = "test-request"
                source = BorrowSource.variant("clover", "debug")
            }

            val result = client.dispatch(request, includeSourceInBody = true) as AcquireResult.Success
            assertEquals(23L, result.account.uid)
            val sent = server.takeRequest()
            assertEquals("/v1/account/nana7mi", sent.path)
            assertEquals("clover-debug", sent.getHeader(BorrowSource.HEADER_SOURCE))
            assertEquals("clover", sent.getHeader(BorrowSource.HEADER_APP))

            val body = sent.body.readUtf8()
            val envelope = Util.gson.fromJson(body, JsonObject::class.java)
            assertEquals(12L, envelope["uid"].asLong)
            assertEquals("test-request", envelope["requestId"].asString)
            assertEquals("clover-debug", envelope["source"].asString)
            assertEquals("clover", envelope["app"].asString)
            val signature = Mac.getInstance("HmacSHA256").apply {
                init(SecretKeySpec(key.toByteArray(), algorithm))
            }.doFinal(body.toByteArray()).toHex()
            assertEquals(signature, sent.getHeader("X-Shaft-Sign"))

            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "60"))
            val limited = client.dispatch(request, includeSourceInBody = false) as AcquireResult.RateLimited
            assertEquals(60L, limited.info.retryAfterSeconds)
            val legacy = server.takeRequest()
            assertEquals("clover-debug", legacy.getHeader(BorrowSource.HEADER_SOURCE))
            assertFalse(Util.gson.fromJson(legacy.body.readUtf8(), JsonObject::class.java).has("source"))
        }
    }

    @Test
    fun `borrowed Pixiv requests preserve only the explicit authorization header`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse())
            val client = OkHttpClient.Builder().addInterceptor(HeaderInterceptor(useLoggedInAccount = false)).build()
            val request = Request.Builder().url(server.url("/v1/search/illust"))
                .header("Authorization", "Bearer test-loan")
                .build()

            client.newCall(request).execute().close()
            assertEquals(listOf("Bearer test-loan"), server.takeRequest().headers.values("Authorization"))
        }
    }

    @Test
    fun `config parses bypass flag fail-closed and bypass lookup signs body without maxAgeMs`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(
                """{"uid":12,"nana7miSearchEnabled":true,"nana7miRequestIdEnabled":true,"nana7miSourceEnabled":true}""",
            ))
            server.enqueue(MockResponse().setBody(
                """{"uid":12,"nana7miSearchEnabled":true,"nana7miRequestIdEnabled":true,"nana7miSourceEnabled":true,"nana7miSearchCacheBypassEnabled":true}""",
            ))
            server.enqueue(MockResponse().setBody("""{"hit":false,"storeToken":"bypass-receipt"}"""))

            val key = "mock-service-key"
            val client = PixshaftBorrowClient(server.url("/").toString(), key)

            val defaultConfig = client.config(12L)
            assertNull(defaultConfig.nana7miSearchCacheBypassEnabled)
            assertEquals("/v1/config?uid=12", server.takeRequest().path)

            val enabledConfig = client.config(12L)
            assertEquals(true, enabledConfig.nana7miSearchCacheBypassEnabled)
            assertEquals("/v1/config?uid=12", server.takeRequest().path)

            val source = BorrowSource.variant("clover", "debug")
            val response = client.lookupCache(
                query = SearchCacheLookup(
                    uid = 12L,
                    kind = "illust",
                    key = "a".repeat(64),
                    maxAgeMs = null,
                    page = "first",
                    keyword = "原神",
                    requestId = "req-bypass-1",
                    source = source.id,
                    app = source.app,
                ),
                source = source,
                bypassCache = true,
            )
            assertEquals(false, response?.hit)
            assertEquals("bypass-receipt", response?.storeToken)

            val sent = server.takeRequest()
            assertEquals("/v1/account/nana7mi/search-cache/bypass", sent.path)
            assertEquals("clover-debug", sent.getHeader(BorrowSource.HEADER_SOURCE))
            assertEquals("clover", sent.getHeader(BorrowSource.HEADER_APP))

            val body = sent.body.readUtf8()
            val envelope = Util.gson.fromJson(body, JsonObject::class.java)
            assertEquals(12L, envelope["uid"].asLong)
            assertEquals("first", envelope["page"].asString)
            assertEquals("原神", envelope["keyword"].asString)
            assertFalse(envelope.has("maxAgeMs"))
            val signature = Mac.getInstance("HmacSHA256").apply {
                init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), algorithm))
            }.doFinal(body.toByteArray(Charsets.UTF_8)).toHex()
            assertEquals(signature, sent.getHeader("X-Shaft-Sign"))
            assertTrue(sent.getHeader("X-Shaft-Sign")?.isNotEmpty() == true)
        }
    }

    @Test
    fun `borrowed token refresh uses Pixiv Android OAuth client credentials and headers`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(
                """{"access_token":"new-access","refresh_token":"new-refresh","expires_in":3600,"user":{"id":"23","is_premium":true}}""",
            ))
            val client = OkHttpClient.Builder()
                .addInterceptor(HeaderInterceptor(useLoggedInAccount = false, useAndroidHeaders = true))
                .build()
            val authApi = Retrofit.Builder()
                .baseUrl(server.url("/"))
                .addConverterFactory(GsonConverterFactory.create())
                .client(client)
                .build()
                .create(OAuthAPI::class.java)

            val outcome = refreshBorrowedToken(23L, "old-refresh", authApi) as TokenRefreshOutcome.Success
            assertEquals("new-access", outcome.tokens.accessToken)
            assertEquals("new-refresh", outcome.tokens.refreshToken)
            assertEquals(3600, outcome.tokens.expiresInSeconds)
            assertEquals(23L, outcome.tokens.reportedUid)
            assertEquals(true, outcome.tokens.reportedIsPremium)

            val sent = server.takeRequest()
            assertEquals("/auth/token", sent.path)
            assertNull(sent.getHeader("Authorization"))
            assertEquals("android", sent.getHeader("app-os"))
            assertTrue(sent.getHeader("user-agent")?.startsWith("PixivAndroidApp/") == true)

            val form = sent.body.readUtf8().split("&").associate { pair ->
                val (k, v) = pair.split("=", limit = 2)
                URLDecoder.decode(k, "UTF-8") to URLDecoder.decode(v, "UTF-8")
            }
            assertEquals("old-refresh", form["refresh_token"])
            assertEquals(Client.BORROWED_CLIENT_ID, form["client_id"])
            assertEquals(Client.BORROWED_CLIENT_SECRET, form["client_secret"])
            assertEquals(Client.GRANT_REFRESH_TOKEN, form["grant_type"])
            assertEquals("true", form["include_policy"])
            assertEquals("true", form["get_secure_url"])
        }
    }
}
