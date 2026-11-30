package ceui.lisa.slinky.ui

import ceui.lisa.slinky.core.LoadState
import ceui.lisa.slinky.core.PixivListRepository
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
import ceui.lisa.slinky.network.search.BorrowedSearchKind
import ceui.lisa.slinky.network.search.PremiumSearch
import ceui.lisa.slinky.network.search.SearchBorrowing
import ceui.lisa.slinky.network.search.SearchCacheKey
import ceui.lisa.slinky.network.search.isPixivSearchCursor
import ceui.lisa.slinky.ui.novel.NovelHolder
import ceui.lisa.slinky.ui.novel.SortType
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
        kind = BorrowedSearchKind.ILLUST,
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
        kind = BorrowedSearchKind.NOVEL,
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
    override val keepEmptySearchPages = true

    override suspend fun suspendRefresh(fragment: F) {
        val word = keyword()
        val order = sort()
        pageRequests.refresh {
            refreshFrom(fragment) { pager.first(word, order) }
            // A restored view should use this query's cursor for its footer.
            (refreshState.value as? LoadState.LOADED)?.let { loadMoreState.value = it }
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

internal suspend fun searchBorrowedNovels(search: suspend (String?) -> NovelResponse): NovelResponse {
    val page = search(BORROWED_NOVEL_SEARCH_TARGET)
    return if (page.novels.isNullOrEmpty()) search(null) else page
}

internal class PremiumSearchPager<Page : Any>(
    private val kind: BorrowedSearchKind,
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

    suspend fun first(keyword: String, sort: String): Page {
        val viewer = account().user
        val uid = viewer?.id
        var newBorrowing: SearchBorrowing? = null
        val result = when {
            keyword.isBlank() -> emptyPage()
            viewer?.isPremium() == true || !sort.requiresPremium() -> directSearch(keyword, sort)
            else -> {
                val loan = if (uid != null && uid > 0) borrow(uid) else null
                if (uid == null || loan == null) {
                    previewSearch(keyword)
                } else {
                    newBorrowing = loan
                    val word = keyword.trim()
                    loan.session.executeFirstPage {
                        requesterUid = uid
                        idempotencyEnabled = loan.idempotencyEnabled
                        serialStage = "search_first"
                        requestStage = kind.path
                        cache = loan.cache(uid) { SearchCacheKey.first(kind, word, sort) }
                        fallback {
                            newBorrowing = null
                            previewSearch(keyword)
                        }
                        postProcess(sanitize)
                        request { access -> borrowedSearch(word, sort, access.authorizationHeader()) }
                    }
                }
            }
        }
        currentCoroutineContext().ensureActive()
        if (account().user?.id != uid) return emptyPage()
        ownerUid = uid
        borrowing = newBorrowing
        return result
    }

    suspend fun next(nextUrl: String): Page {
        val uid = account().user?.id
        if (uid != ownerUid) return emptyPage()
        val loan = borrowing
        val validCursor = isPixivSearchCursor(nextUrl, kind.path) ||
            (loan == null && isPixivSearchCursor(nextUrl, kind.previewPath))
        if (!validCursor) return emptyPage()
        val result = if (loan == null || uid == null) {
            directNext(nextUrl)
        } else {
            loan.session.executeNextPage {
                requesterUid = uid
                idempotencyEnabled = loan.idempotencyEnabled
                serialStage = "search_next"
                requestStage = kind.path
                cache = loan.cache(uid) { SearchCacheKey.next(kind, nextUrl) }
                postProcess(sanitize)
                directRequest { emptyPage() }
                endPagination { emptyPage() }
                request { access -> borrowedNext(nextUrl, access.authorizationHeader()) }
            }
        }
        return if (account().user?.id == uid) result else emptyPage()
    }

    private inline fun SearchBorrowing.cache(uid: Long, key: () -> SearchCacheKey) =
        searchCache?.takeIf { idempotencyEnabled }?.page(uid, key(), pageType, includeSourceInBody, publicPage)
}

private fun String.requiresPremium(): Boolean =
    this == SortType.POPULAR || this == SortType.POPULAR_FOR_MALE || this == SortType.POPULAR_FOR_FEMALE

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
