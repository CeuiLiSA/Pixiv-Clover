package ceui.lisa.slinky.network.search

import android.content.Context
import android.os.SystemClock
import ceui.lisa.slinky.BuildConfig
import ceui.lisa.slinky.network.Client
import ceui.lisa.slinky.network.api.OAuthAPI
import ceui.pixiv.nana7mi.session.AcquireResult
import ceui.pixiv.nana7mi.session.AccountDispatcher
import ceui.pixiv.nana7mi.session.AccountPayloadUpdater
import ceui.pixiv.nana7mi.session.AccountTokenRefresher
import ceui.pixiv.nana7mi.session.BorrowSource
import ceui.pixiv.nana7mi.session.BorrowedSession
import ceui.pixiv.nana7mi.session.FetchEventOutcome
import ceui.pixiv.nana7mi.session.MembershipPolicy
import ceui.pixiv.nana7mi.session.Nana7miSessionEngine
import ceui.pixiv.nana7mi.session.PixivOAuthFailureMatcher
import ceui.pixiv.nana7mi.session.RateLimitInfo
import ceui.pixiv.nana7mi.session.RefreshedTokens
import ceui.pixiv.nana7mi.session.SessionEvent
import ceui.pixiv.nana7mi.session.SessionObserver
import ceui.pixiv.nana7mi.session.TokenRefreshOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import retrofit2.HttpException
import timber.log.Timber
import java.io.File

internal data class SearchRateLimitNotice(
    val uid: Long,
    val scope: String?,
    val retryAfterSeconds: Long?,
    val resetsAtMs: Long?,
    val observedAtMs: Long,
)

internal object PremiumSearch {
    val isConfigured: Boolean get() = BuildConfig.PIXSHAFT_HMAC.isNotBlank()
    @Volatile
    private var host: BorrowSearchHost? = null

    private val _rateLimitedNotice = MutableStateFlow<SearchRateLimitNotice?>(null)
    val rateLimitedNotice: StateFlow<SearchRateLimitNotice?> = _rateLimitedNotice.asStateFlow()

    fun initialize(context: Context) {
        if (isConfigured) host = BorrowSearchHost(context.applicationContext ?: context)
    }

    suspend fun borrow(uid: Long): SearchBorrowing? = host?.borrow(uid)

    internal fun recordRateLimit(uid: Long, info: RateLimitInfo, nowMs: Long = System.currentTimeMillis()) {
        if (uid <= 0L) return
        _rateLimitedNotice.value = SearchRateLimitNotice(
            uid = uid,
            scope = info.scope,
            retryAfterSeconds = info.retryAfterSeconds,
            resetsAtMs = info.resetsAtMs,
            observedAtMs = nowMs,
        )
    }

    fun clearRateLimit(uid: Long? = null, invalidateConfig: Boolean = false) {
        val current = _rateLimitedNotice.value
        if (uid == null || current == null || current.uid == uid) {
            _rateLimitedNotice.value = null
        }
        if (invalidateConfig) {
            host?.invalidateConfig()
        }
    }
}

internal data class SearchBorrowing(
    val session: BorrowedSession<LoanAccount>,
    val idempotencyEnabled: Boolean,
    val searchCache: PixshaftSearchCache? = null,
    val includeSourceInBody: Boolean = false,
    val cacheBypassEnabled: Boolean = false,
)

private class BorrowSearchHost(context: Context) {
    private val client = PixshaftBorrowClient("https://pixshaft.com/", BuildConfig.PIXSHAFT_HMAC)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val outbox = BorrowReportOutbox(File(context.noBackupFilesDir, "borrow-reports"), client)
    private val searchCache = PixshaftSearchCache(client, scope)
    private val configMutex = Mutex()
    @Volatile private var cachedConfig: CachedConfig? = null
    private val engine = Nana7miSessionEngine.create<LoanAccount> {
        borrowSource = BorrowSource.variant("clover", BuildConfig.BUILD_TYPE)
        dispatcher = AccountDispatcher { request ->
            val includeSource = cachedConfig?.value?.nana7miSourceEnabled == true
            val result = client.dispatch(request, includeSource)
            when (result) {
                is AcquireResult.RateLimited ->
                    PremiumSearch.recordRateLimit(request.requesterUid, result.info)
                is AcquireResult.Success ->
                    PremiumSearch.clearRateLimit(request.requesterUid)
                else -> Unit
            }
            result
        }
        tokenRefresher = AccountTokenRefresher { uid, refreshToken ->
            refreshBorrowedToken(uid, refreshToken)
        }
        payloadUpdater = AccountPayloadUpdater { previous, tokens, premium ->
            previous.copy(
                access_token = tokens.accessToken,
                refresh_token = tokens.refreshToken,
                expires_in = tokens.expiresInSeconds,
                user = previous.user.copy(is_premium = MembershipPolicy.merge(previous.user.is_premium, premium)),
            )
        }
        reportStore = outbox
        authFailureClassifier = PixivOAuthFailureMatcher.classifier(
            httpStatus = { (it as? HttpException)?.code() },
            errorBody = { (it as HttpException).response()?.errorBody()?.use { body -> body.string() } },
        )
        observer = CloverSessionObserver
    }

    init {
        outbox.start(scope)
    }

    suspend fun borrow(uid: Long): SearchBorrowing? {
        val config = loadConfig(uid) ?: return null
        if (config.nana7miSearchEnabled != true) return null
        return SearchBorrowing(
            session = engine.newSession(),
            idempotencyEnabled = config.nana7miRequestIdEnabled == true,
            searchCache = searchCache,
            includeSourceInBody = config.nana7miSourceEnabled == true,
            cacheBypassEnabled = config.nana7miSearchCacheBypassEnabled == true,
        )
    }

    fun invalidateConfig() {
        cachedConfig = null
    }

    private suspend fun loadConfig(uid: Long): BorrowConfig? = configMutex.withLock {
        cachedConfig?.let { entry ->
            if (entry.value.uid == uid && SystemClock.elapsedRealtime() - entry.loadedAt < CONFIG_TTL_MS) {
                return@withLock entry.value
            }
        }
        try {
            client.config(uid).takeIf { it.uid == uid }?.also {
                cachedConfig = CachedConfig(it, SystemClock.elapsedRealtime())
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    private data class CachedConfig(val value: BorrowConfig, val loadedAt: Long)

    private companion object {
        const val CONFIG_TTL_MS = 5 * 60_000L
    }
}

internal fun refreshBorrowedToken(
    uid: Long,
    refreshToken: String,
    authApi: OAuthAPI = Client.borrowedAuthApi,
): TokenRefreshOutcome = try {
    // A blocking call lets the session finish persisting any rotated token even if the search is cancelled.
    val response = authApi.refreshToken(
        refresh_token = refreshToken,
        client_id = Client.BORROWED_CLIENT_ID,
        client_secret = Client.BORROWED_CLIENT_SECRET,
        get_secure_url = true,
    ).execute()
    val account = response.body()
    val reportedUid = account?.user?.id?.takeIf { it > 0 }
    if (response.isSuccessful && account != null && !account.access_token.isNullOrBlank() &&
        !account.refresh_token.isNullOrBlank() && (reportedUid == null || reportedUid == uid)
    ) {
        TokenRefreshOutcome.Success(RefreshedTokens.create {
            accessToken = account.access_token
            this.refreshToken = account.refresh_token
            expiresInSeconds = account.expires_in ?: 0
            this.reportedUid = reportedUid
            reportedIsPremium = account.user?.is_premium
        })
    } else {
        val body = response.errorBody()?.use { it.string() }.orEmpty()
        val failure = IllegalStateException("Borrowed OAuth refresh failed (${response.code()})")
        if (response.code() == PixivOAuthFailureMatcher.HTTP_BAD_REQUEST &&
            (PixivOAuthFailureMatcher.isInvalidRefreshTokenError(body) || body.contains("invalid_grant"))
        ) {
            TokenRefreshOutcome.InvalidRefreshToken(failure)
        } else {
            TokenRefreshOutcome.Failed(failure)
        }
    }
} catch (ce: CancellationException) {
    throw ce
} catch (error: Exception) {
    TokenRefreshOutcome.Failed(error)
}

private object CloverSessionObserver : SessionObserver {
    private const val TAG = "CloverBorrowSession"

    override fun onEvent(event: SessionEvent) {
        when (event) {
            is SessionEvent.RetryScheduled -> Timber.tag(TAG).d(
                "stage=%s retry=%d kind=%s remaining_ms=%d",
                event.stage,
                event.attempt,
                event.failureKind.wire,
                event.remainingBudgetMs,
            )
            is SessionEvent.FetchCompleted -> {
                if (event.outcome !is FetchEventOutcome.Success) {
                    Timber.tag(TAG).d(
                        "stage=fetch outcome=%s source=%s",
                        event.outcome,
                        event.source.id,
                    )
                }
            }
            is SessionEvent.CacheOperationFailed -> Timber.tag(TAG).d(
                "stage=%s cache_%s=error error=%s",
                event.stage,
                event.operation.wire,
                event.cause.javaClass.simpleName,
            )
            is SessionEvent.TokenRefreshInvalidGrant -> Timber.tag(TAG).w(
                "stage=refresh invalid_grant queued=%s",
                event.invalidationQueued,
            )
            is SessionEvent.TokenRefreshFailed -> Timber.tag(TAG).w(
                "stage=refresh failed error=%s",
                event.cause.javaClass.simpleName,
            )
            is SessionEvent.OnlineReportPersistFailed -> Timber.tag(TAG).w(
                "stage=online_report persist_failed",
            )
            is SessionEvent.PaginationEnded -> Timber.tag(TAG).d(
                "stage=%s pagination_ended reason=%s",
                event.stage,
                event.reason.wire,
            )
            else -> Unit
        }
    }
}
