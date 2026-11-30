package ceui.lisa.slinky.network.search

import android.content.Context
import android.os.SystemClock
import ceui.lisa.slinky.BuildConfig
import ceui.lisa.slinky.network.Client
import ceui.pixiv.nana7mi.session.AccountDispatcher
import ceui.pixiv.nana7mi.session.AccountPayloadUpdater
import ceui.pixiv.nana7mi.session.AccountTokenRefresher
import ceui.pixiv.nana7mi.session.AuthFailureClassifier
import ceui.pixiv.nana7mi.session.BorrowSource
import ceui.pixiv.nana7mi.session.BorrowedSession
import ceui.pixiv.nana7mi.session.MembershipPolicy
import ceui.pixiv.nana7mi.session.Nana7miSessionEngine
import ceui.pixiv.nana7mi.session.RefreshedTokens
import ceui.pixiv.nana7mi.session.TokenRefreshOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import retrofit2.HttpException
import java.io.File

internal object PremiumSearch {
    val isConfigured: Boolean get() = BuildConfig.PIXSHAFT_HMAC.isNotBlank()
    private var host: BorrowSearchHost? = null

    fun initialize(context: Context) {
        if (isConfigured) host = BorrowSearchHost(context)
    }

    suspend fun borrow(uid: Long): SearchBorrowing? = host?.borrow(uid)
}

internal data class SearchBorrowing(
    val session: BorrowedSession<LoanAccount>,
    val idempotencyEnabled: Boolean,
    val searchCache: PixshaftSearchCache? = null,
    val includeSourceInBody: Boolean = false,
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
            client.dispatch(request, includeSource)
        }
        tokenRefresher = AccountTokenRefresher(::refreshBorrowedToken)
        payloadUpdater = AccountPayloadUpdater { previous, tokens, premium ->
            previous.copy(
                access_token = tokens.accessToken,
                refresh_token = tokens.refreshToken,
                expires_in = tokens.expiresInSeconds,
                user = previous.user.copy(is_premium = MembershipPolicy.merge(previous.user.is_premium, premium)),
            )
        }
        reportStore = outbox
        authFailureClassifier = AuthFailureClassifier { error ->
            error is HttpException && error.code() == 400 &&
                error.response()?.errorBody()?.use { it.string().isPixivOauthError() } == true
        }
    }

    init {
        outbox.start(scope)
    }

    suspend fun borrow(uid: Long): SearchBorrowing? {
        val config = loadConfig(uid) ?: return null
        if (config.nana7miSearchEnabled != true) return null
        return SearchBorrowing(
            engine.newSession(),
            idempotencyEnabled = config.nana7miRequestIdEnabled == true,
            searchCache = searchCache,
            includeSourceInBody = config.nana7miSourceEnabled == true,
        )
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

private fun refreshBorrowedToken(uid: Long, refreshToken: String): TokenRefreshOutcome = try {
    // A blocking call lets the session finish persisting any rotated token even if the search is cancelled.
    val response = Client.borrowedAuthApi.refreshToken(refreshToken).execute()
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
        if (response.code() == 400 && (body.contains(Client.TOKEN_ERROR_2) || body.contains("invalid_grant"))) {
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

private fun String.isPixivOauthError(): Boolean = contains(Client.TOKEN_ERROR_1) || contains(Client.TOKEN_ERROR_2)
