package tv.own.owntv.features.home

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.model.HomeRow
import tv.own.owntv.core.network.ConnectivityObserver
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.sync.work.CatalogSyncScheduler

/** What a [TrendingRefresher] call did; the callers only act on [STARTED]. */
enum class TrendingRefreshResult {
    /** A forced refresh was queued for the profile's playlists. */
    STARTED,

    /** Auto: the last forced refresh is newer than the allowed age. */
    NOT_STALE,

    /** Manual: the last manual refresh is newer than the cooldown. */
    COOLING_DOWN,

    /** The device has no internet; nothing was queued and no timer was started. */
    OFFLINE,

    /** Auto: Now trending is turned off for the profile. */
    DISABLED,

    /** The profile has no playlists to refresh. */
    NO_SOURCES,

    /** Every playlist failed to queue; no timer was started, so the next call tries again. */
    FAILED,
}

/** What the refresher reads and does, apart from its own timers — a seam so the rules run in plain JVM tests. */
interface TrendingRefreshEnvironment {
    fun isOnline(): Boolean
    suspend fun trendingEnabled(profileId: Long): Boolean
    suspend fun sourceIds(profileId: Long): List<Long>
    suspend fun enqueueForced(sourceId: Long)
}

/** Where the refresher keeps the time of its last refreshes. Device-local: a restored backup must not carry it. */
interface TrendingRefreshTimes {
    fun lastForced(profileId: Long): Long
    fun lastManual(profileId: Long): Long
    fun markForced(profileId: Long, atMs: Long)
    fun markManual(profileId: Long, atMs: Long)
}

/**
 * Keeps Now trending current. Core's own rebuild only re-downloads the TMDB list every few days, so a
 * TV that is left on, or opened once a day, can show a list that is days old. This forces a refresh
 * ([CatalogSyncScheduler.enqueueTrendingRefresh] with `force = true`) for each of the profile's
 * playlists, but at most once per [DEFAULT_MAX_AGE_MS] automatically and once per [MANUAL_COOLDOWN_MS]
 * by hand, so it is never a download loop.
 */
class TrendingRefresher(
    private val environment: TrendingRefreshEnvironment,
    private val times: TrendingRefreshTimes,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    // Startup and resume both fire in the first seconds of a launch; the lock makes the second one
    // see the first one's timestamp instead of queueing the same downloads twice.
    private val lock = Mutex()

    /**
     * Startup and resume. Refreshes only when online, Now trending is on, the profile has playlists, and
     * the last forced refresh is at least [maxAgeMs] old.
     */
    suspend fun refreshIfStale(profileId: Long, maxAgeMs: Long = DEFAULT_MAX_AGE_MS): TrendingRefreshResult {
        if (profileId < 0) return TrendingRefreshResult.NO_SOURCES
        return lock.withLock {
            val now = clock()
            when {
                !environment.isOnline() -> TrendingRefreshResult.OFFLINE
                !environment.trendingEnabled(profileId) -> TrendingRefreshResult.DISABLED
                !isOlderThan(times.lastForced(profileId), now, maxAgeMs) -> TrendingRefreshResult.NOT_STALE
                else -> enqueueAll(profileId, now, manual = false)
            }
        }
    }

    /** The Refresh now action: ignores the 24 hour age, but not the [MANUAL_COOLDOWN_MS] between presses. */
    suspend fun refreshNow(profileId: Long): TrendingRefreshResult {
        if (profileId < 0) return TrendingRefreshResult.NO_SOURCES
        return lock.withLock {
            val now = clock()
            when {
                !environment.isOnline() -> TrendingRefreshResult.OFFLINE
                !isOlderThan(times.lastManual(profileId), now, MANUAL_COOLDOWN_MS) -> TrendingRefreshResult.COOLING_DOWN
                else -> enqueueAll(profileId, now, manual = true)
            }
        }
    }

    private suspend fun enqueueAll(profileId: Long, now: Long, manual: Boolean): TrendingRefreshResult {
        val sourceIds = environment.sourceIds(profileId)
        if (sourceIds.isEmpty()) return TrendingRefreshResult.NO_SOURCES
        var queued = 0
        sourceIds.forEach { id ->
            try {
                environment.enqueueForced(id)
                queued++
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // One playlist failing to queue does not stop the others.
            }
        }
        if (queued == 0) return TrendingRefreshResult.FAILED
        times.markForced(profileId, now)
        if (manual) times.markManual(profileId, now)
        return TrendingRefreshResult.STARTED
    }

    /** A clock set back counts as old: a timer from "the future" must not block refreshing until it catches up. */
    private fun isOlderThan(lastMs: Long, now: Long, ageMs: Long): Boolean =
        now < lastMs || now - lastMs >= ageMs

    companion object {
        const val DEFAULT_MAX_AGE_MS = 24L * 60 * 60 * 1000
        const val MANUAL_COOLDOWN_MS = 5L * 60 * 1000

        fun create(
            context: Context,
            settings: SettingsRepository,
            sourceDao: SourceDao,
            connectivity: ConnectivityObserver,
            scheduler: CatalogSyncScheduler,
        ): TrendingRefresher = TrendingRefresher(
            environment = object : TrendingRefreshEnvironment {
                override fun isOnline() = connectivity.isOnlineNow()
                override suspend fun trendingEnabled(profileId: Long) =
                    HomeRow.TRENDING !in settings.homeConfig(profileId).first().hidden
                override suspend fun sourceIds(profileId: Long) = sourceDao.sourceIdsForProfile(profileId)
                override suspend fun enqueueForced(sourceId: Long) {
                    scheduler.enqueueTrendingRefresh(sourceId, force = true)
                }
            },
            times = PrefsTrendingRefreshTimes(context),
        )
    }
}

/** SharedPreferences rather than DataStore: two longs per profile, read once per launch, app-local. */
private class PrefsTrendingRefreshTimes(context: Context) : TrendingRefreshTimes {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun lastForced(profileId: Long) = prefs.getLong("forced_$profileId", 0L)
    override fun lastManual(profileId: Long) = prefs.getLong("manual_$profileId", 0L)
    override fun markForced(profileId: Long, atMs: Long) = prefs.edit().putLong("forced_$profileId", atMs).apply()
    override fun markManual(profileId: Long, atMs: Long) = prefs.edit().putLong("manual_$profileId", atMs).apply()

    private companion object {
        const val PREFS = "trending_refresh"
    }
}
