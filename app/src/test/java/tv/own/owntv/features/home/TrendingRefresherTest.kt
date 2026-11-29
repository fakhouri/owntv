package tv.own.owntv.features.home

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TrendingRefresherTest {

    private class FakeEnvironment : TrendingRefreshEnvironment {
        var online = true
        var trendingOn = true
        var sources: List<Long> = listOf(1L, 2L)
        var failFor: Set<Long> = emptySet()
        val enqueued = mutableListOf<Long>()

        override fun isOnline() = online
        override suspend fun trendingEnabled(profileId: Long) = trendingOn
        override suspend fun sourceIds(profileId: Long) = sources
        override suspend fun enqueueForced(sourceId: Long) {
            if (sourceId in failFor) error("queue failed")
            enqueued += sourceId
        }
    }

    private class FakeTimes : TrendingRefreshTimes {
        val forced = mutableMapOf<Long, Long>()
        val manual = mutableMapOf<Long, Long>()
        override fun lastForced(profileId: Long) = forced[profileId] ?: 0L
        override fun lastManual(profileId: Long) = manual[profileId] ?: 0L
        override fun markForced(profileId: Long, atMs: Long) { forced[profileId] = atMs }
        override fun markManual(profileId: Long, atMs: Long) { manual[profileId] = atMs }
    }

    private val hour = 60L * 60 * 1000
    private val minute = 60L * 1000
    private val profile = 7L

    private lateinit var env: FakeEnvironment
    private lateinit var times: FakeTimes
    private var now = 100 * 24 * hour
    private lateinit var refresher: TrendingRefresher

    @Before
    fun setUp() {
        env = FakeEnvironment()
        times = FakeTimes()
        now = 100 * 24 * hour
        refresher = TrendingRefresher(env, times, clock = { now })
    }

    // --- refreshIfStale ---

    @Test
    fun firstLaunchRefreshesEverySourceForced() = runBlocking {
        assertEquals(TrendingRefreshResult.STARTED, refresher.refreshIfStale(profile))
        assertEquals(listOf(1L, 2L), env.enqueued)
        assertEquals(now, times.lastForced(profile))
    }

    @Test
    fun withinTwentyFourHoursDoesNothing() = runBlocking {
        times.markForced(profile, now - 23 * hour)
        assertEquals(TrendingRefreshResult.NOT_STALE, refresher.refreshIfStale(profile))
        assertTrue(env.enqueued.isEmpty())
        assertEquals(now - 23 * hour, times.lastForced(profile))
    }

    @Test
    fun exactlyTwentyFourHoursIsStale() = runBlocking {
        times.markForced(profile, now - 24 * hour)
        assertEquals(TrendingRefreshResult.STARTED, refresher.refreshIfStale(profile))
    }

    @Test
    fun secondCallRightAfterIsNotStale() = runBlocking {
        refresher.refreshIfStale(profile)
        env.enqueued.clear()
        assertEquals(TrendingRefreshResult.NOT_STALE, refresher.refreshIfStale(profile))
        assertTrue(env.enqueued.isEmpty())
    }

    @Test
    fun customMaxAgeIsHonoured() = runBlocking {
        times.markForced(profile, now - 2 * hour)
        assertEquals(TrendingRefreshResult.NOT_STALE, refresher.refreshIfStale(profile, maxAgeMs = 3 * hour))
        assertEquals(TrendingRefreshResult.STARTED, refresher.refreshIfStale(profile, maxAgeMs = 1 * hour))
    }

    @Test
    fun offlineDoesNothingAndKeepsTheTimer() = runBlocking {
        env.online = false
        assertEquals(TrendingRefreshResult.OFFLINE, refresher.refreshIfStale(profile))
        assertTrue(env.enqueued.isEmpty())
        assertEquals(0L, times.lastForced(profile))
    }

    @Test
    fun trendingOffDoesNothing() = runBlocking {
        env.trendingOn = false
        assertEquals(TrendingRefreshResult.DISABLED, refresher.refreshIfStale(profile))
        assertTrue(env.enqueued.isEmpty())
    }

    @Test
    fun noSourcesDoesNothingAndKeepsTheTimer() = runBlocking {
        env.sources = emptyList()
        assertEquals(TrendingRefreshResult.NO_SOURCES, refresher.refreshIfStale(profile))
        assertEquals(0L, times.lastForced(profile))
    }

    @Test
    fun noProfileDoesNothing() = runBlocking {
        assertEquals(TrendingRefreshResult.NO_SOURCES, refresher.refreshIfStale(-1L))
        assertTrue(env.enqueued.isEmpty())
    }

    @Test
    fun aClockSetBackDoesNotBlockRefreshing() = runBlocking {
        times.markForced(profile, now + 30 * 24 * hour)
        assertEquals(TrendingRefreshResult.STARTED, refresher.refreshIfStale(profile))
    }

    @Test
    fun oneSourceFailingStillRefreshesTheOthers() = runBlocking {
        env.failFor = setOf(1L)
        assertEquals(TrendingRefreshResult.STARTED, refresher.refreshIfStale(profile))
        assertEquals(listOf(2L), env.enqueued)
        assertEquals(now, times.lastForced(profile))
    }

    @Test
    fun everySourceFailingKeepsTheTimerSoTheNextCallRetries() = runBlocking {
        env.failFor = setOf(1L, 2L)
        assertEquals(TrendingRefreshResult.FAILED, refresher.refreshIfStale(profile))
        assertEquals(0L, times.lastForced(profile))
        env.failFor = emptySet()
        assertEquals(TrendingRefreshResult.STARTED, refresher.refreshIfStale(profile))
    }

    @Test
    fun profilesKeepSeparateTimers() = runBlocking {
        refresher.refreshIfStale(profile)
        env.enqueued.clear()
        assertEquals(TrendingRefreshResult.STARTED, refresher.refreshIfStale(profile + 1))
        assertEquals(listOf(1L, 2L), env.enqueued)
    }

    // --- refreshNow ---

    @Test
    fun manualRefreshIgnoresTheTwentyFourHourAge() = runBlocking {
        times.markForced(profile, now - 1 * minute)
        assertEquals(TrendingRefreshResult.STARTED, refresher.refreshNow(profile))
        assertEquals(listOf(1L, 2L), env.enqueued)
    }

    @Test
    fun manualRefreshHasAFiveMinuteCooldown() = runBlocking {
        assertEquals(TrendingRefreshResult.STARTED, refresher.refreshNow(profile))
        env.enqueued.clear()

        now += 4 * minute + 59_000
        assertEquals(TrendingRefreshResult.COOLING_DOWN, refresher.refreshNow(profile))
        assertTrue(env.enqueued.isEmpty())

        now += 1_000
        assertEquals(TrendingRefreshResult.STARTED, refresher.refreshNow(profile))
        assertEquals(listOf(1L, 2L), env.enqueued)
    }

    @Test
    fun manualRefreshRestartsTheAutomaticTimer() = runBlocking {
        refresher.refreshNow(profile)
        env.enqueued.clear()
        assertEquals(TrendingRefreshResult.NOT_STALE, refresher.refreshIfStale(profile))
        assertTrue(env.enqueued.isEmpty())
    }

    @Test
    fun automaticRefreshDoesNotStartTheManualCooldown() = runBlocking {
        refresher.refreshIfStale(profile)
        env.enqueued.clear()
        assertEquals(TrendingRefreshResult.STARTED, refresher.refreshNow(profile))
    }

    @Test
    fun manualRefreshOfflineDoesNotUseTheCooldown() = runBlocking {
        env.online = false
        assertEquals(TrendingRefreshResult.OFFLINE, refresher.refreshNow(profile))
        env.online = true
        assertEquals(TrendingRefreshResult.STARTED, refresher.refreshNow(profile))
    }

    @Test
    fun manualRefreshWithoutSourcesDoesNothing() = runBlocking {
        env.sources = emptyList()
        assertEquals(TrendingRefreshResult.NO_SOURCES, refresher.refreshNow(profile))
        assertEquals(0L, times.lastManual(profile))
    }

    // --- anchoredTrendingIndex ---

    @Test
    fun theTitleOnScreenKeepsItsPlaceWhenTheListReorders() {
        assertEquals(0, anchoredTrendingIndex("b", 2, listOf("b", "a", "c")))
        assertEquals(3, anchoredTrendingIndex("b", 1, listOf("a", "c", "d", "b")))
    }

    @Test
    fun aTitleThatLeftTheListKeepsTheOldPositionClamped() {
        assertEquals(1, anchoredTrendingIndex("gone", 1, listOf("a", "b", "c")))
        assertEquals(2, anchoredTrendingIndex("gone", 5, listOf("a", "b", "c")))
    }

    @Test
    fun noPreviousTitleKeepsThePositionClamped() {
        assertEquals(0, anchoredTrendingIndex(null, 0, listOf("a", "b")))
        assertEquals(1, anchoredTrendingIndex(null, 4, listOf("a", "b")))
    }

    @Test
    fun anEmptyListIsIndexZero() {
        assertEquals(0, anchoredTrendingIndex("a", 3, emptyList()))
    }
}
