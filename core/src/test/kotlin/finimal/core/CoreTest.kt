package finimal.core

import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CoreTest {
    private val min = 60 * TICKS_PER_SECOND
    private val runtime = 24 * min

    @Test fun stopNearStartStoresZero() {
        assertEquals(PlayState(0, false, 1), ResumeRules.onStop(null, 1 * TICKS_PER_SECOND * 30, runtime, 1))
    }

    @Test fun stopInMiddleKeepsPosition() {
        assertEquals(PlayState(10 * min, false, 1), ResumeRules.onStop(null, 10 * min, runtime, 1))
    }

    @Test fun stopNearEndMarksPlayed() {
        assertEquals(PlayState(0, true, 1), ResumeRules.onStop(null, 22 * min, runtime, 1))
    }

    @Test fun shortItemInMiddleMarksPlayed() {
        assertEquals(PlayState(0, true, 1), ResumeRules.onStop(null, 2 * min, 4 * min, 1))
    }

    @Test fun unknownRuntimeMarksPlayed() {
        assertTrue(ResumeRules.onStop(null, 5 * min, null, 1).played)
    }

    @Test fun rewatchInMiddleKeepsPlayed() {
        assertTrue(ResumeRules.onStop(PlayState(0, true, 0), 10 * min, runtime, 1).played)
    }

    @Test fun newerWins() {
        val local = PlayState(5, false, 200)
        assertTrue(shouldPush(local, null))
        assertTrue(shouldPush(local, PlayState(0, false, null)))
        assertTrue(shouldPush(local, PlayState(0, true, 100)))
        assertFalse(shouldPush(local, PlayState(0, true, 300)))
    }

    @Test fun idleStopKeepsTheLastReportsDate() {
        val paused = PlayState(10 * min, false, 200)
        assertEquals(paused, idleStop(paused, 10 * min, runtime))
        // A newer play on another device (date 300) still wins the flush.
        assertFalse(shouldPush(idleStop(paused, 10 * min, runtime)!!, PlayState(15 * min, false, 300)))
    }

    @Test fun idleStopNearTheEndMarksPlayedOnTheOldDate() {
        assertEquals(PlayState(0, true, 200), idleStop(PlayState(23 * min, false, 200), 23 * min, runtime))
    }

    @Test fun idleStopWithNothingPendingRecordsNothing() {
        assertNull(idleStop(null, 10 * min, runtime))
    }

    @Test fun pendingStoreSurvivesReloadAndKeepsNewerWrites() {
        val f = File.createTempFile("pending", ".json")
        f.delete()
        f.deleteOnExit()
        val a = PlayState(1, false, 1)
        val b = PlayState(2, false, 2)
        val store = PendingStore(f)
        store.put("x", a)
        store.put("x", b)
        store.confirm("x", a)
        val reloaded = PendingStore(f)
        assertEquals(b, reloaded.get("x"))
        reloaded.confirm("x", b)
        assertNull(PendingStore(f).get("x"))
    }

    @Test fun aListRowReadsAStateWithoutWaitingForASave() {
        val f = File.createTempFile("pending", ".json")
        f.delete()
        f.deleteOnExit()
        val store = PendingStore(f)
        store.put("x", PlayState(1, false, 1))
        // A save holds the store's lock until its bytes are on disk.
        val read = synchronized(store) { CompletableFuture.supplyAsync { store.get("x") }.get(10, TimeUnit.SECONDS) }
        assertEquals(PlayState(1, false, 1), read)
    }

    private fun ep(id: String, played: Boolean = false, at: Long? = null) =
        EpisodeRef(id, if (at != null) PlayState(0, played, at) else null)

    @Test fun keepNextFromScratch() {
        assertEquals(listOf("1", "2"), keepNextWindow(listOf(ep("1"), ep("2"), ep("3")), 2))
    }

    @Test fun keepNextKeepsUnfinishedAnchor() {
        val eps = listOf(ep("1", true, 1), ep("2", false, 5), ep("3"), ep("4"), ep("5"))
        assertEquals(listOf("2", "3", "4"), keepNextWindow(eps, 2))
    }

    @Test fun keepNextUsesMostRecentNotHighest() {
        val eps = listOf(ep("1", true, 9), ep("2"), ep("3", true, 1), ep("4"))
        assertEquals(listOf("2"), keepNextWindow(eps, 1))
    }

    @Test fun keepNextTiedTimestampsAnchorOnLatestEpisode() {
        val eps = listOf(ep("1", true, 7), ep("2", true, 7), ep("3", true, 7), ep("4"), ep("5"))
        assertEquals(listOf("4", "5"), keepNextWindow(eps, 2))
    }

    @Test fun pendingStoreKeepsCorruptFile() {
        val f = File.createTempFile("pending", ".json")
        f.writeText("{not json")
        val store = PendingStore(f)
        assertNull(store.get("x"))
        store.put("x", PlayState(1, false, 1))
        assertEquals("{not json", File(f.path + ".corrupt").readText())
    }

    @Test fun keepNextDeletesOnlyPlayedAutoOutsideWindow() {
        val eps = listOf(ep("1", true, 1), ep("2", true, 2), ep("3"), ep("4"))
        val window = keepNextWindow(eps, 1)
        assertEquals(listOf("3"), window)
        assertEquals(listOf("2"), keepNextDeletions(setOf("2", "3", "4"), eps, window))
    }

    @Test fun evictsOldestUnpinnedUntilUnderLimit() {
        val entries = listOf(
            CacheEntry("pinned", 500, 0, true),
            CacheEntry("old", 30, 1, false),
            CacheEntry("playing", 30, 2, false),
            CacheEntry("new", 30, 3, false),
        )
        assertEquals(listOf("old"), evictionOrder(entries, 60, protectedKey = "playing"))
        assertEquals(listOf("old", "new"), evictionOrder(entries, 10, protectedKey = "playing"))
        assertEquals(emptyList(), evictionOrder(entries, 90))
    }

    @Test fun bufferLimitKeepsReserveFree() {
        val gb = 1_000_000_000L
        assertEquals(5 * gb, bufferLimit(5 * gb, 1 * gb, 50 * gb, 64 * gb))
        assertEquals(800_000_000L, bufferLimit(5 * gb, 3 * gb, 1 * gb, 64 * gb))
        assertEquals(0, bufferLimit(5 * gb, 0, 1 * gb, 16 * gb))
    }

    @Test fun pendingStoreKeepsStateWhenDiskWriteFails() {
        val dir = File.createTempFile("pending", "")
        dir.delete()
        dir.mkdirs()
        dir.deleteOnExit()
        val store = PendingStore(File(dir, "p.json"))
        dir.setWritable(false)
        try {
            store.put("x", PlayState(1, false, 1))
            assertEquals(PlayState(1, false, 1), store.get("x"))
        } finally {
            dir.setWritable(true)
        }
    }

    @Test fun pendingStoreBatchesPutAllAndConfirmAll() {
        val f = File.createTempFile("pending-batch", ".json")
        f.delete()
        f.deleteOnExit()
        val store = PendingStore(f)
        assertTrue(store.isEmpty())
        val a = PlayState(0, true, 10)
        val b = PlayState(0, true, 20)
        val bNewer = PlayState(500, true, 30)
        store.putAll(mapOf("a" to a, "b" to b))
        assertFalse(store.isEmpty())
        store.put("b", bNewer)
        store.confirmAll(mapOf("a" to a, "b" to b))
        assertNull(store.get("a"))
        assertEquals(bNewer, store.get("b"))
        assertFalse(store.isEmpty())
        store.confirmAll(mapOf("b" to bNewer))
        assertTrue(store.isEmpty())
        assertTrue(PendingStore(f).isEmpty())
    }

    @Test fun writeAtomicallyWithoutSyncReplacesContent() {
        val f = File.createTempFile("cache-snap", ".json")
        f.deleteOnExit()
        f.writeAtomically("first", sync = false)
        assertEquals("first", f.readText())
        f.writeAtomically("second", sync = false)
        assertEquals("second", f.readText())
    }

    @Test fun catchingLetsACancellationThroughAndCatchesTheRest() {
        assertFailsWith<CancellationException> { catching { throw CancellationException("left the screen") } }
        assertTrue(catching { error("server down") }.isFailure)
    }
}
