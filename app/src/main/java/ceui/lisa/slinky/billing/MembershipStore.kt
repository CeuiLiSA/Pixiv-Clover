package ceui.lisa.slinky.billing

import android.os.SystemClock
import androidx.lifecycle.LiveData
import androidx.lifecycle.asLiveData
import ceui.lisa.slinky.network.Settings
import ceui.lisa.slinky.network.rank.RankClient
import ceui.lisa.slinky.network.search.PremiumSearch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong

/**
 * Process-wide membership state scoped strictly to the currently logged-in Pixiv UID.
 * Switching accounts or logging out clears the state immediately so no stale PRO/MAX
 * badge or quota leaks across accounts.
 */
object MembershipStore {
    private const val REFRESH_TTL_MS = 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshMutex = Mutex()
    private val stateEpoch = AtomicLong(0L)
    private val _state = MutableStateFlow(MembershipSnapshot())

    val state: StateFlow<MembershipSnapshot> = _state.asStateFlow()
    val stateLiveData: LiveData<MembershipSnapshot> by lazy { state.asLiveData() }

    internal var api: BillingApi = BillingApiClient.instance
    internal var currentUidProvider: () -> Long = { Settings.loggedInAccount.user?.id ?: -1L }
    internal var elapsedClock: () -> Long = { SystemClock.elapsedRealtime() }
    internal var wallClock: () -> Long = { System.currentTimeMillis() }
    internal var onPlanActivated: (Long) -> Unit = { uid ->
        RankClient.instance.invalidatePlan(uid)
        PremiumSearch.clearRateLimit(uid, invalidateConfig = true)
    }

    fun currentTier(): CloverTier {
        val uid = currentUidProvider()
        val snap = _state.value
        if (uid <= 0L || snap.uid != uid) return CloverTier.FREE
        return snap.activeTier(wallClock())
    }

    fun refreshAsync(force: Boolean = false) {
        scope.launch { refresh(force) }
    }

    suspend fun refresh(force: Boolean = false): MembershipSnapshot = refreshMutex.withLock {
        val uid = currentUidProvider()
        if (uid <= 0L) {
            val empty = MembershipSnapshot()
            _state.value = empty
            return@withLock empty
        }
        val nowElapsed = elapsedClock()
        val existing = _state.value
        if (!force && existing.uid == uid && existing.plan != null &&
            nowElapsed - existing.lastUpdatedElapsedMs < REFRESH_TTL_MS
        ) {
            return@withLock existing
        }
        val loadingState = if (existing.uid == uid) {
            existing.copy(loading = true, error = null)
        } else {
            MembershipSnapshot(uid = uid, loading = true)
        }
        val previousTier = if (existing.uid == uid) existing.activeTier(wallClock()) else CloverTier.FREE
        val epochBeforeFetch = stateEpoch.get()
        _state.value = loadingState

        return@withLock try {
            val response = api.fetchQuota(uid)
            if (stateEpoch.get() != epochBeforeFetch) {
                _state.value
            } else if (currentUidProvider() != uid) {
                val cleared = MembershipSnapshot(uid = currentUidProvider())
                _state.value = cleared
                cleared
            } else if (response == null) {
                val fallback = loadingState.copy(loading = false)
                _state.value = fallback
                fallback
            } else {
                val nowWall = wallClock()
                val offset = response.serverTime?.let { it - nowWall } ?: 0L
                val next = MembershipSnapshot(
                    uid = uid,
                    plan = response.plan?.toSnapshot(),
                    quotas = response.quotas.orEmpty().mapNotNull { it.toWindow() },
                    serverTimeOffsetMs = offset,
                    loading = false,
                    error = null,
                    lastUpdatedElapsedMs = elapsedClock(),
                )
                _state.value = next
                if (next.activeTier(nowWall).level > previousTier.level) {
                    onPlanActivated(uid)
                }
                next
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Exception) {
            Timber.d(err, "MembershipStore.refresh failed for uid=%d", uid)
            if (stateEpoch.get() != epochBeforeFetch) {
                return@withLock _state.value
            }
            val failed = if (currentUidProvider() == uid) {
                loadingState.copy(loading = false, error = err.message ?: "刷新会员状态失败")
            } else {
                MembershipSnapshot(uid = currentUidProvider())
            }
            _state.value = failed
            failed
        }
    }

    fun applyVerifiedPurchase(
        uid: Long,
        plan: PlanSnapshot?,
        quotas: List<QuotaWindow>,
        serverTime: Long?,
    ) {
        if (uid <= 0L || currentUidProvider() != uid) return
        stateEpoch.incrementAndGet()
        val offset = serverTime?.let { it - wallClock() } ?: _state.value.serverTimeOffsetMs
        val current = _state.value
        _state.value = MembershipSnapshot(
            uid = uid,
            plan = plan ?: current.takeIf { it.uid == uid }?.plan,
            quotas = if (quotas.isNotEmpty()) quotas else current.takeIf { it.uid == uid }?.quotas.orEmpty(),
            serverTimeOffsetMs = offset,
            loading = false,
            error = null,
            lastUpdatedElapsedMs = elapsedClock(),
        )
        onPlanActivated(uid)
    }

    fun resetForAccountChange() {
        stateEpoch.incrementAndGet()
        val uid = currentUidProvider()
        _state.value = MembershipSnapshot(uid = uid)
        if (uid > 0L) {
            refreshAsync(force = true)
        }
    }

    internal fun resetForTest() {
        stateEpoch.set(0L)
        _state.value = MembershipSnapshot()
        api = BillingApiClient.instance
        currentUidProvider = { Settings.loggedInAccount.user?.id ?: -1L }
        elapsedClock = { SystemClock.elapsedRealtime() }
        wallClock = { System.currentTimeMillis() }
        onPlanActivated = { uid ->
            RankClient.instance.invalidatePlan(uid)
            PremiumSearch.clearRateLimit(uid, invalidateConfig = true)
        }
    }
}
