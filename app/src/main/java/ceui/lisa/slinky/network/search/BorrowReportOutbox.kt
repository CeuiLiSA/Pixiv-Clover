package ceui.lisa.slinky.network.search

import android.util.AtomicFile
import android.os.SystemClock
import ceui.lisa.slinky.network.Util
import ceui.pixiv.nana7mi.session.AccountReportStore
import ceui.pixiv.nana7mi.session.ReportDeliveryOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest

internal class BorrowReportOutbox(
    private val directory: File,
    private val client: PixshaftBorrowClient,
) : AccountReportStore<LoanAccount> {
    private val mutex = Mutex()
    private val wakeups = Channel<Unit>(Channel.CONFLATED)
    private val retryAfter = mutableMapOf<Long, Long>()

    fun start(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            while (true) {
                val uids = pendingUids()
                if (uids.isEmpty()) {
                    wakeups.receive()
                } else {
                    // The session attempts online reports immediately. Retry pending reports in the background.
                    for (uid in uids) attemptOnline(uid)
                    if (pendingUids().isNotEmpty()) {
                        // New reports wake the worker without clearing the backoff of unrelated UIDs.
                        withTimeoutOrNull(RETRY_DELAY_MS) { wakeups.receive() }
                    }
                }
            }
        }
    }

    override suspend fun persistOnline(uid: Long, payload: LoanAccount): Boolean = persist(uid) {
        PendingReport(account = payload)
    }

    override suspend fun persistInvalidRefreshToken(uid: Long, refreshToken: String): Boolean {
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(refreshToken.toByteArray(Charsets.UTF_8))
            .toHex()
        return persist(uid) { file ->
            (read(file) ?: PendingReport()).copy(refreshTokenHash = hash)
        }
    }

    override suspend fun attemptOnline(uid: Long): ReportDeliveryOutcome = withContext(Dispatchers.IO) {
        mutex.withLock {
            if ((retryAfter[uid] ?: 0L) > SystemClock.elapsedRealtime()) {
                return@withLock ReportDeliveryOutcome.QUEUED
            }
            try {
                val file = reportFile(uid)
                val report = read(file)
                if (report == null) {
                    retryAfter.remove(uid)
                    return@withLock ReportDeliveryOutcome.DELIVERED
                }
                val account = report.account
                if (account != null && !client.reportOnline(uid, account)) {
                    return@withLock defer(uid)
                }
                val hash = report.refreshTokenHash
                if (hash != null) {
                    if (account != null) write(file, PendingReport(refreshTokenHash = hash))
                    if (!client.reportInvalid(uid, hash)) return@withLock defer(uid)
                }
                file.delete()
                retryAfter.remove(uid)
                ReportDeliveryOutcome.DELIVERED
            } catch (ce: CancellationException) {
                throw ce
            } catch (error: Exception) {
                Timber.w("Borrowed account report deferred (%s)", error.javaClass.simpleName)
                defer(uid)
            }
        }
    }

    private fun defer(uid: Long): ReportDeliveryOutcome {
        retryAfter[uid] = SystemClock.elapsedRealtime() + RETRY_DELAY_MS
        return ReportDeliveryOutcome.QUEUED
    }

    private suspend fun persist(uid: Long, report: (AtomicFile) -> PendingReport): Boolean =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                try {
                    val file = reportFile(uid)
                    write(file, report(file))
                    retryAfter.remove(uid)
                    wakeups.trySend(Unit)
                    true
                } catch (error: Exception) {
                    Timber.w("Borrowed account report could not be saved (%s)", error.javaClass.simpleName)
                    false
                }
            }
        }

    private fun pendingUids(): List<Long> = directory.list().orEmpty()
        .mapNotNull { it.removeSuffix(".bak").toLongOrNull() }
        .distinct()

    private fun reportFile(uid: Long) = AtomicFile(File(directory, uid.toString()))

    private fun read(file: AtomicFile): PendingReport? = try {
        Util.gson.fromJson(file.readFully().decodeToString(), PendingReport::class.java)
    } catch (_: FileNotFoundException) {
        null
    }

    private fun write(file: AtomicFile, report: PendingReport) {
        val bytes = Util.gson.toJson(report).encodeToByteArray()
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            stream.fd.sync()
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
        // AtomicFile can log a failed rename or sync without throwing.
        check(file.readFully().contentEquals(bytes))
    }

    private data class PendingReport(val account: LoanAccount? = null, val refreshTokenHash: String? = null)

    private companion object {
        const val RETRY_DELAY_MS = 60_000L
    }
}
