package ceui.lisa.slinky.ui

import ceui.lisa.slinky.core.LoadState
import ceui.lisa.slinky.core.PixivListRepository
import ceui.lisa.slinky.core.RefreshHint
import ceui.lisa.slinky.models.AccountResponse
import ceui.lisa.slinky.models.Illust
import ceui.lisa.slinky.models.IllustResponse
import ceui.lisa.slinky.models.Novel
import ceui.lisa.slinky.models.NovelResponse
import ceui.lisa.slinky.models.User
import ceui.lisa.slinky.network.Client
import ceui.lisa.slinky.network.ObjectPool
import ceui.lisa.slinky.network.Settings
import ceui.lisa.slinky.network.paging.ListShow
import ceui.lisa.slinky.network.search.BORROWED_NOVEL_SEARCH_TARGET
import ceui.lisa.slinky.network.search.BORROWED_SEARCH_AI_TYPE
import ceui.lisa.slinky.network.search.PremiumSearch
import ceui.lisa.slinky.network.search.SearchBorrowing
import ceui.lisa.slinky.network.search.SearchCacheKey
import ceui.lisa.slinky.network.search.isPixivSearchCursor
import ceui.lisa.slinky.network.search.previewPath
import ceui.lisa.slinky.network.search.searchPath
import ceui.lisa.slinky.ui.novel.NovelHolder
import ceui.lisa.slinky.ui.novel.SortType
import ceui.pixiv.nana7mi.session.BorrowFallbackTarget
import ceui.pixiv.nana7mi.session.FirstPageHooks
import ceui.pixiv.nana7mi.session.NextPageHooks
import ceui.pixiv.nana7mi.session.PixivSearchRouting
import ceui.pixiv.nana7mi.session.SearchCacheKind
import ceui.pixiv.nana7mi.session.SearchRouteDecision
import ceui.pixiv.nana7mi.session.executeFirstPage
import ceui.pixiv.nana7mi.session.executeNextPage
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal fun <F : NavFragment> illustSearchRepository(
    keyword: () -> String,
    sort: () -> String,
): PixivListRepository<Illust, F> = SearchListRepository(
    keyword, sort,
    pager = PremiumSearchPager(
        kind = SearchCacheKind.ILLUST,
        directSearch = { word, order -> Client.appApi.searchIllust(word, order) },
        previewSearch = { word -> Client.appApi.popularIllust(word) },
        borrowedSearch = { word, order, auth ->
            Client.borrowedSearchApi.borrowedIllustSearch(auth, word, order, BORROWED_SEARCH_AI_TYPE)
        },
        directNext = { url -> Client.appApi.nextIllustSearch(url) },
        borrowedNext = { url, auth -> Client.borrowedSearchApi.nextIllustSearch(url, auth) },
        emptyPage = { IllustResponse() },
        pageType = IllustResponse::class.java,
        publicPage = IllustResponse::forSharedCache,
        sanitize = IllustResponse::withViewerState,
    ),
    mapper = ::IllustItem,
)

internal fun <F : NavFragment> popularNovelSearchRepository(
    keyword: () -> String,
): PixivListRepository<Novel, F> = SearchListRepository(
    keyword, sort = { SortType.POPULAR },
    pager = PremiumSearchPager(
        kind = SearchCacheKind.NOVEL,
        directSearch = { word, order -> Client.appApi.searchNovel(word, order) },
        previewSearch = { word -> Client.appApi.popularNovel(word) },
        borrowedSearch = { word, order, auth ->
            searchBorrowedNovels { target ->
                Client.borrowedSearchApi.borrowedNovelSearch(auth, word, order, target, BORROWED_SEARCH_AI_TYPE)
            }
        },
        directNext = { url -> Client.appApi.nextNovelSearch(url) },
        borrowedNext = { url, auth -> Client.borrowedSearchApi.nextNovelSearch(url, auth) },
        emptyPage = { NovelResponse() },
        pageType = NovelResponse::class.java,
        publicPage = NovelResponse::forSharedCache,
        sanitize = NovelResponse::withViewerState,
    ),
    mapper = ::NovelHolder,
)

private class SearchListRepository<T, F : NavFragment, Page : ListShow<T>>(
    private val keyword: () -> String,
    private val sort: () -> String,
    private val pager: PremiumSearchPager<Page>,
    mapper: (T) -> SlinkyItem,
) : PixivListRepository<T, F>(loader = { pager.first(keyword(), sort()) }, dataMapper = mapper) {
    private val pageRequests = SearchPageRequests()
    private val emptyCacheBypass = EmptyCacheBypassState()
    override val keepEmptySearchPages = true

    override suspend fun suspendRefresh(fragment: F) =
        suspendRefresh(fragment, RefreshHint.pullToRefresh())

    override suspend fun suspendRefresh(fragment: F, hint: RefreshHint) {
        val word = keyword()
        val order = sort()
        pageRequests.refresh {
            val bypass = emptyCacheBypass.beginRefresh(hint.cause, word, order)
            var fromCache: Boolean? = null
            var rawEmpty = false
            refreshFrom(fragment) {
                pager.first(word, order, bypassCache = bypass) { cached -> fromCache = cached }
                    .also { rawEmpty = it.displayList.isEmpty() }
            }
            val loaded = refreshState.value as? LoadState.LOADED
            emptyCacheBypass.onRefreshLoaded(
                keyword = word,
                sort = order,
                fromCache = fromCache,
                rawEmpty = rawEmpty,
                hasNext = loaded?.hasNext != false,
                canBypassCache = pager.canBypassCache,
            )
            // A restored view should use this query's cursor for its footer.
            loaded?.let { loadMoreState.value = it }
        }
    }

    override suspend fun suspendLoadMore(fragment: F) {
        val cursor = nextUrl.value
        pageRequests.next {
            if (cursor == nextUrl.value) {
                super.suspendLoadMore(fragment)
            } else {
                loadMoreState.value = LoadState.LOADED(hasContent = true, hasNext = !nextUrl.value.isNullOrEmpty())
            }
        }
    }

    override suspend fun loadNextPage(nextUrl: String): ListShow<T> = pager.next(nextUrl)
}

internal class SearchPageRequests {
    private val pageMutex = Mutex()
    private var latestRefresh = 0L

    // Repository commands start on Main. Publish a response and its cursor together under this mutex.
    suspend fun refresh(load: suspend () -> Unit) {
        val generation = ++latestRefresh
        pageMutex.withLock {
            if (generation == latestRefresh) load()
        }
    }

    suspend fun next(load: suspend () -> Unit) = pageMutex.withLock { load() }
}

internal class EmptyCacheBypassState {
    private var emptyCachedQuery: Pair<String, String>? = null

    fun beginRefresh(cause: RefreshHint.Cause, keyword: String, sort: String): Boolean {
        val query = keyword.trim() to sort
        val bypass = cause == RefreshHint.Cause.RETRY && emptyCachedQuery == query
        if (!bypass) {
            emptyCachedQuery = null
        }
        return bypass
    }

    fun onRefreshLoaded(
        keyword: String,
        sort: String,
        fromCache: Boolean?,
        rawEmpty: Boolean,
        hasNext: Boolean,
        canBypassCache: Boolean,
    ) {
        emptyCachedQuery = if (fromCache == true && rawEmpty && !hasNext && canBypassCache) {
            keyword.trim() to sort
        } else {
            null
        }
    }
}

internal suspend fun searchBorrowedNovels(search: suspend (String?) -> NovelResponse): NovelResponse {
    val page = search(BORROWED_NOVEL_SEARCH_TARGET)
    return if (page.novels.isNullOrEmpty()) search(null) else page
}

internal class PremiumSearchPager<Page : Any>(
    private val kind: SearchCacheKind,
    private val directSearch: suspend (String, String) -> Page,
    private val previewSearch: suspend (String) -> Page,
    private val borrowedSearch: suspend (String, String, String) -> Page,
    private val directNext: suspend (String) -> Page,
    private val borrowedNext: suspend (String, String) -> Page,
    private val emptyPage: () -> Page,
    private val sanitize: (Page) -> Page,
    private val pageType: Class<Page>,
    private val publicPage: (Page) -> Page,
    private val account: () -> AccountResponse = { Settings.loggedInAccount },
    private val borrow: suspend (Long) -> SearchBorrowing? = PremiumSearch::borrow,
) {
    private var ownerUid: Long? = null
    private var borrowing: SearchBorrowing? = null
    private var bypassCacheForSession: Boolean = false

    val canBypassCache: Boolean
        get() = borrowing?.canBypassCache == true

    suspend fun first(
        keyword: String,
        sort: String,
        bypassCache: Boolean = false,
        onBorrowedResult: (fromCache: Boolean) -> Unit = {},
    ): Page {
        val viewer = account().user
        val uid = viewer?.id
        var newBorrowing: SearchBorrowing? = null
        var newBypassCache = false
        var borrowedFromCache: Boolean? = null
        val result = if (keyword.isBlank()) {
            emptyPage()
        } else {
            when (val route = PixivSearchRouting.decide(
                isPremium = viewer?.isPremium() == true,
                sortType = sort,
                borrowingEnabled = true,
            )) {
                SearchRouteDecision.PlainSearch -> directSearch(keyword, sort)
                is SearchRouteDecision.PopularPreview -> previewSearch(keyword)
                is SearchRouteDecision.BorrowedOfficial -> {
                    val loan = if (uid != null && uid > 0) borrow(uid) else null
                    if (uid == null || loan == null) {
                        when (route.fallbackTarget) {
                            BorrowFallbackTarget.POPULAR_PREVIEW -> previewSearch(keyword)
                            BorrowFallbackTarget.PLAIN_SEARCH -> directSearch(keyword, sort)
                        }
                    } else {
                        newBorrowing = loan
                        val word = keyword.trim()
                        val effectiveBypass = bypassCache && loan.canBypassCache
                        newBypassCache = effectiveBypass
                        loan.session.executeFirstPage {
                            requesterUid = uid
                            idempotencyEnabled = loan.idempotencyEnabled
                            this.bypassCache = effectiveBypass
                            serialStage = "search_first"
                            requestStage = kind.searchPath
                            cache = loan.cache { SearchCacheKey.first(kind, word, sort) }
                            hooks = object : FirstPageHooks {
                                override fun onBorrowedPageResult(fromCache: Boolean) {
                                    borrowedFromCache = fromCache
                                }
                            }
                            fallback {
                                newBorrowing = null
                                newBypassCache = false
                                when (route.fallbackTarget) {
                                    BorrowFallbackTarget.POPULAR_PREVIEW -> previewSearch(keyword)
                                    BorrowFallbackTarget.PLAIN_SEARCH -> directSearch(keyword, sort)
                                }
                            }
                            postProcess(sanitize)
                            request { access -> borrowedSearch(word, sort, access.authorizationHeader()) }
                        }
                    }
                }
            }
        }
        currentCoroutineContext().ensureActive()
        if (account().user?.id != uid) return emptyPage()
        ownerUid = uid
        borrowing = newBorrowing
        bypassCacheForSession = newBypassCache
        borrowedFromCache?.let(onBorrowedResult)
        return result
    }

    suspend fun next(
        nextUrl: String,
        onBorrowedResult: (fromCache: Boolean) -> Unit = {},
    ): Page {
        val uid = account().user?.id
        if (uid != ownerUid) return emptyPage()
        val loan = borrowing
        val validCursor = isPixivSearchCursor(nextUrl, kind.searchPath) ||
            (loan == null && isPixivSearchCursor(nextUrl, kind.previewPath))
        if (!validCursor) return emptyPage()
        var borrowedFromCache: Boolean? = null
        val result = if (loan == null || uid == null) {
            directNext(nextUrl)
        } else {
            loan.session.executeNextPage {
                requesterUid = uid
                idempotencyEnabled = loan.idempotencyEnabled
                bypassCache = bypassCacheForSession
                serialStage = "search_next"
                requestStage = kind.searchPath
                cache = loan.cache { SearchCacheKey.next(kind, nextUrl) }
                hooks = object : NextPageHooks {
                    override fun onBorrowedPageResult(fromCache: Boolean) {
                        borrowedFromCache = fromCache
                    }
                }
                postProcess(sanitize)
                directRequest { emptyPage() }
                endPagination { emptyPage() }
                request { access -> borrowedNext(nextUrl, access.authorizationHeader()) }
            }
        }
        if (account().user?.id != uid) return emptyPage()
        borrowedFromCache?.let(onBorrowedResult)
        return result
    }

    private val SearchBorrowing.canBypassCache: Boolean
        get() = cacheBypassEnabled && idempotencyEnabled && searchCache != null

    private inline fun SearchBorrowing.cache(key: () -> SearchCacheKey) =
        searchCache?.takeIf { idempotencyEnabled }?.page(key(), pageType, includeSourceInBody, publicPage)
}

private fun User.withViewerState(): User = copy(is_followed = ObjectPool.get<User>(id).value?.is_followed)

private fun IllustResponse.withViewerState(): IllustResponse = copy(
    illusts = illusts.orEmpty().filter(Illust::isPublicSearchResult).map { illust ->
        illust.copy(
            is_bookmarked = ObjectPool.get<Illust>(illust.id).value?.is_bookmarked,
            is_muted = ObjectPool.get<Illust>(illust.id).value?.is_muted,
            user = illust.user?.withViewerState(),
        )
    },
)

private fun NovelResponse.withViewerState(): NovelResponse = copy(
    novels = novels.orEmpty().filter(Novel::isPublicSearchResult).map { novel ->
        novel.copy(
            is_bookmarked = ObjectPool.get<Novel>(novel.id).value?.is_bookmarked,
            is_muted = ObjectPool.get<Novel>(novel.id).value?.is_muted,
            user = novel.user?.withViewerState(),
        )
    },
)

private fun Illust.isPublicSearchResult(): Boolean = visible != false && (restrict ?: 0) == 0

private fun Novel.isPublicSearchResult(): Boolean =
    visible != false && is_mypixiv_only != true && (restrict ?: 0) == 0

internal fun IllustResponse.forSharedCache(): IllustResponse = copy(
    illusts = illusts.orEmpty().filter(Illust::isPublicSearchResult).map {
        it.copy(is_bookmarked = null, is_muted = null, user = it.user?.forSharedCache())
    },
)

internal fun NovelResponse.forSharedCache(): NovelResponse = copy(
    novels = novels.orEmpty().filter(Novel::isPublicSearchResult).map {
        it.copy(is_bookmarked = null, is_muted = null, user = it.user?.forSharedCache())
    },
)

private fun User.forSharedCache(): User = copy(
    is_followed = null,
    mail_address = null,
    is_mail_authorized = null,
    require_policy_agreement = null,
)
