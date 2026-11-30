package ceui.lisa.slinky.network.search

import ceui.lisa.slinky.network.Util
import ceui.lisa.slinky.network.paging.ListShow
import ceui.pixiv.nana7mi.session.BorrowSource
import ceui.pixiv.nana7mi.session.BorrowedPageCache
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import timber.log.Timber
import java.net.URLEncoder
import java.security.MessageDigest

internal const val BORROWED_SEARCH_AI_TYPE = 0
internal const val BORROWED_NOVEL_SEARCH_TARGET = "partial_match_for_tags"
// Shaft uses its stable window for popularity searches without a date range.
internal const val SEARCH_CACHE_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1_000

internal enum class BorrowedSearchKind(val wire: String, val listField: String) {
    ILLUST("illust", "illusts"),
    NOVEL("novel", "novels");

    val path: String get() = "/v1/search/$wire"
    val previewPath: String get() = "/v1/search/popular-preview/$wire"
}

internal class SearchCacheKey private constructor(
    val kind: BorrowedSearchKind,
    val hash: String,
    val page: String,
    val keyword: String?,
) {
    companion object {
        fun first(kind: BorrowedSearchKind, keyword: String, sort: String): SearchCacheKey {
            val encodedWord = URLEncoder.encode(keyword, "UTF-8")
            // Shaft v1 field order. Keep the parameters and the novel title fallback in sync with the Pixiv requests.
            val novelParams = if (kind == BorrowedSearchKind.NOVEL) {
                "|search_target=$BORROWED_NOVEL_SEARCH_TARGET|title_fallback=true"
            } else {
                ""
            }
            val canonical = "v1|${kind.wire}|first|word=$encodedWord|sort=$sort$novelParams|search_ai_type=$BORROWED_SEARCH_AI_TYPE"
            return SearchCacheKey(kind, hash(canonical), "first", keyword)
        }

        fun next(kind: BorrowedSearchKind, url: String): SearchCacheKey =
            SearchCacheKey(kind, hash("v1|${kind.wire}|next|$url"), "next", null)

        private fun hash(canonical: String): String =
            MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8)).toHex()
    }
}

internal data class SearchCacheLookup(
    val uid: Long,
    val kind: String,
    val key: String,
    val maxAgeMs: Long,
    val page: String,
    val keyword: String?,
    val requestId: String,
    val source: String?,
    val app: String?,
)

internal data class SearchCacheResponse(val hit: Boolean?, val page: JsonElement?, val storeToken: String?)

internal class PixshaftSearchCache(private val client: PixshaftBorrowClient, scope: CoroutineScope) {
    private val fills = Channel<suspend () -> Unit>(capacity = 16)

    init {
        scope.launch(Dispatchers.IO) {
            for (fill in fills) {
                try {
                    fill()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (error: Exception) {
                    Timber.d("Search cache fill failed (%s)", error.javaClass.simpleName)
                }
            }
        }
    }

    fun <Page : Any> page(
        uid: Long,
        key: SearchCacheKey,
        type: Class<Page>,
        includeSource: Boolean,
        publicPage: (Page) -> Page,
    ): BorrowedPageCache<Page> = object : BorrowedPageCache<Page> {
        private var storeToken: String? = null

        override suspend fun lookup(requestId: String?, source: BorrowSource): Page? {
            if (requestId == null) return null
            val query = SearchCacheLookup(
                uid, key.kind.wire, key.hash, SEARCH_CACHE_MAX_AGE_MS, key.page, key.keyword, requestId,
                source.id.takeIf { includeSource }, source.app.takeIf { includeSource },
            )
            val response = client.lookupCache(query, source) ?: return null
            if (response.hit == false) storeToken = response.storeToken
            if (response.hit != true || response.page?.isJsonObject != true) return null
            return withContext(Dispatchers.Default) { decode(response.page.asJsonObject, key.kind, type) }
        }

        override fun store(page: Page) {
            val token = storeToken?.takeIf { it.isNotBlank() } ?: return
            storeToken = null
            fills.trySend {
                client.storeCache(uid, key, token, Util.gson.toJsonTree(publicPage(page)).asJsonObject)
            }
        }
    }

    private fun <Page : Any> decode(wire: JsonObject, kind: BorrowedSearchKind, type: Class<Page>): Page? {
        val items = wire.get(kind.listField)?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
        if (items.any { !it.isJsonObject }) return null
        val page = Util.gson.fromJson(wire, type) ?: return null
        val url = (page as? ListShow<*>)?.nextPageUrl
        return page.takeIf { url.isNullOrBlank() || isPixivSearchCursor(url, kind.path) }
    }
}

internal fun isPixivSearchCursor(raw: String, vararg paths: String): Boolean {
    val url = HttpUrl.parse(raw) ?: return false
    return url.isHttps && url.host() == "app-api.pixiv.net" && url.port() == 443 &&
        url.username().isEmpty() && url.password().isEmpty() && url.fragment() == null &&
        url.encodedPath() in paths
}
