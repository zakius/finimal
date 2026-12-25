package finimal.core

import kotlin.test.Test
import kotlin.test.assertEquals

class ResumeGuardTest {
    private val runtime = 40 * 60 * TICKS_PER_SECOND
    private val resumed = 20 * 60 * TICKS_PER_SECOND

    @Test fun reportAtZeroRightAfterResumeKeepsResumePoint() =
        assertEquals(resumed, ResumeGuard.position(resumed, 0, runtime, 5_000, seeked = false))

    @Test fun seekToStartPassesThrough() =
        assertEquals(0, ResumeGuard.position(resumed, 0, runtime, 5_000, seeked = true))

    @Test fun afterGuardWindowPassesThrough() =
        assertEquals(0, ResumeGuard.position(resumed, 0, runtime, 31_000, seeked = false))

    @Test fun playFromStartIsNotGuarded() =
        assertEquals(TICKS_PER_SECOND, ResumeGuard.position(0, TICKS_PER_SECOND, runtime, 5_000, seeked = false))

    @Test fun normalProgressPassesThrough() =
        assertEquals(resumed + TICKS_PER_SECOND, ResumeGuard.position(resumed, resumed + TICKS_PER_SECOND, runtime, 5_000, seeked = false))

    private val limit = runtime * ResumeRules.MIN_RESUME_PCT / 100

    @Test fun startingAtAnEarlierKeyframeKeepsTheStart() {
        val early = resumed - 9 * TICKS_PER_SECOND
        assertEquals(resumed, ResumeGuard.position(resumed, early, runtime, 1_000, seeked = false))
        assertEquals(resumed, ResumeGuard.position(resumed, early, runtime, 60_000, seeked = false), "a slow connection")
        assertEquals(resumed, ResumeGuard.position(resumed, early, null, 1_000, seeked = false), "an unknown length")
        assertEquals(early, ResumeGuard.position(resumed, early, runtime, 1_000, seeked = true), "a seek there")
    }

    @Test fun aKeyframeUnderTheResumeMinimumKeepsTheResumePoint() {
        val start = limit + TICKS_PER_SECOND
        val reported = ResumeGuard.position(start, limit - 5 * TICKS_PER_SECOND, runtime, 40_000, seeked = false)
        assertEquals(PlayState(start, false, 1), ResumeRules.onStop(null, reported, runtime, 1))
    }

    /** Opens an item and leaves at once, ten times, with a keyframe every 8 s. */
    @Test fun openingAndLeavingMovesTheResumePointBackByTheRewindOnly() {
        var saved = resumed
        repeat(10) {
            val start = saved - 5 * TICKS_PER_SECOND
            val keyframe = start - start % (8 * TICKS_PER_SECOND)
            saved = ResumeGuard.position(start, keyframe, runtime, 1_000, seeked = false)
        }
        assertEquals(resumed - 50 * TICKS_PER_SECOND, saved)
    }
}
