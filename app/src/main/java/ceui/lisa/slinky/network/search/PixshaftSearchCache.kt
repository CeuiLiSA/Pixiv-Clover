package ceui.lisa.slinky.network.search

import ceui.lisa.slinky.network.Util
import ceui.lisa.slinky.network.paging.ListShow
import ceui.pixiv.nana7mi.session.BorrowedPageCache
import ceui.pixiv.nana7mi.session.CacheLookupRequest
import ceui.pixiv.nana7mi.session.CacheStoreRequest
import ceui.pixiv.nana7mi.session.SearchCacheFillReceipt
import ceui.pixiv.nana7mi.session.SearchCacheKind
import ceui.pixiv.nana7mi.session.SearchCacheProtocol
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
import java.util.concurrent.atomic.AtomicReference

internal const val BORROWED_SEARCH_AI_TYPE = 0
internal const val BORROWED_NOVEL_SEARCH_TARGET = "partial_match_for_tags"

internal val SearchCacheKind.listField: String
    get() = when (this) {
        SearchCacheKind.ILLUST -> "illusts"
        SearchCacheKind.NOVEL -> "novels"
    }

internal val SearchCacheKind.searchPath: String
    get() = "/v1/search/$wire"

internal val SearchCacheKind.previewPath: String
    get() = "/v1/search/popular-preview/$wire"

internal class SearchCacheKey private constructor(
    val kind: SearchCacheKind,
    val hash: String,
    val keyword: String?,
) {
    companion object {
        fun first(kind: SearchCacheKind, keyword: String, sort: String): SearchCacheKey {
            // Parameter order matches Shaft v1 canonical keys so Clover and Shaft share L1 cache entries.
            val params: List<Pair<String, Any?>> = when (kind) {
                SearchCacheKind.ILLUST -> listOf(
                    "word" to keyword,
                    "sort" to sort,
                    "search_ai_type" to BORROWED_SEARCH_AI_TYPE,
                )
                SearchCacheKind.NOVEL -> listOf(
                    "word" to keyword,
                    "sort" to sort,
                    "search_target" to BORROWED_NOVEL_SEARCH_TARGET,
                    "title_fallback" to true,
                    "search_ai_type" to BORROWED_SEARCH_AI_TYPE,
                )
            }
            return SearchCacheKey(kind, SearchCacheProtocol.firstPageKey(kind, params), keyword)
        }

        fun next(kind: SearchCacheKind, url: String): SearchCacheKey =
            SearchCacheKey(kind, SearchCacheProtocol.nextPageKey(kind, url), null)
    }
}

internal data class SearchCacheLookup(
    val uid: Long,
    val kind: String,
    val key: String,
    val maxAgeMs: Long?,
    val page: String,
    val keyword: String?,
    val requestId: String,
    val source: String?,
    val app: String?,
)

internal data class SearchCacheResponse(
    val hit: Boolean?,
    val page: JsonElement?,
    val storeToken: String?,
    val ageMs: Long? = null,
)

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
        key: SearchCacheKey,
        type: Class<Page>,
        includeSource: Boolean,
        publicPage: (Page) -> Page,
        maxAgeMs: Long = SearchCacheProtocol.MAX_AGE_STABLE_MS,
    ): BorrowedPageCache<Page> = object : BorrowedPageCache<Page> {
        private val receipt = AtomicReference<SearchCacheFillReceipt?>(null)

        override suspend fun lookup(request: CacheLookupRequest): Page? {
            receipt.set(null)
            val uid = request.requesterUid
            val requestId = request.requestId
            if (uid <= 0L || requestId == null) return null
            val bypassCache = request.bypassCache
            val query = SearchCacheLookup(
                uid = uid,
                kind = key.kind.wire,
                key = key.hash,
                maxAgeMs = maxAgeMs.takeUnless { bypassCache },
                page = request.page.wire,
                keyword = key.keyword,
                requestId = requestId,
                source = request.source.id.takeIf { includeSource },
                app = request.source.app.takeIf { includeSource },
            )
            // Let transport failures propagate so BorrowedSession can apply bounded retry (requestId != null)
            // and cleanly degrade any residual failure to a cache miss.
            val response = client.lookupCache(query, request.source, bypassCache) ?: return null
            val decoded = if (bypassCache || response.hit != true || response.page?.isJsonObject != true) {
                null
            } else {
                withContext(Dispatchers.Default) { decode(response.page.asJsonObject, key.kind, type) }
            }
            if (decoded == null && response.hit == false) {
                receipt.set(SearchCacheFillReceipt.ofOrNull(uid, response.storeToken))
            }
            return decoded
        }

        override fun store(request: CacheStoreRequest<Page>) {
            val fillReceipt = receipt.getAndSet(null) ?: return
            val uid = request.requesterUid
            if (!fillReceipt.matchesRequester(uid)) return
            val publicSnapshot = publicPage(request.value)
            fills.trySend {
                val payload = try {
                    Util.gson.toJsonTree(publicSnapshot).takeIf { it.isJsonObject }?.asJsonObject
                } catch (error: RuntimeException) {
                    Timber.d("Search cache serialize failed (%s)", error.javaClass.simpleName)
                    null
                } ?: return@trySend
                val result = client.storeCache(uid, key.kind, key.hash, fillReceipt.token, payload)
                if (result != null && result.stored != true) {
                    Timber.d("Search cache fill refused (reason=%s)", result.reason ?: "unknown")
                }
            }
        }
    }

    internal fun <Page : Any> decode(wire: JsonObject, kind: SearchCacheKind, type: Class<Page>): Page? {
        val items = wire.get(kind.listField)?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
        if (items.any { !it.isJsonObject }) return null
        val page = try {
            Util.gson.fromJson(wire, type)
        } catch (_: RuntimeException) {
            null
        } ?: return null
        if (page is ListShow<*>) {
            val url = page.nextPageUrl
            if (!url.isNullOrBlank() && !isPixivSearchCursor(url, kind.searchPath)) return null
        }
        return page
    }
}

internal fun isPixivSearchCursor(raw: String, vararg paths: String): Boolean {
    if (raw.isBlank() || !SearchCacheProtocol.isSafePixivNextUrl(raw)) return false
    val url = HttpUrl.parse(raw) ?: return false
    return url.encodedPath() in paths
}
