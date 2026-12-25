package finimal.core

import kotlinx.serialization.Serializable

const val TICKS_PER_SECOND = 10_000_000L
const val TICKS_PER_MS = TICKS_PER_SECOND / 1000

@Serializable
data class PlayState(
    val positionTicks: Long,
    val played: Boolean,
    /** Epoch millis; null when the item was never played. */
    val lastPlayedMs: Long?,
)

/**
 * Mirrors the server's `UserDataManager.UpdatePlayState` with its default limits, for plays the
 * server never saw (offline). Online stops go through `/Sessions/Playing/Stopped`, which runs the
 * server's own logic.
 */
object ResumeRules {
    const val MIN_RESUME_PCT = 5
    const val MAX_RESUME_PCT = 90
    const val MIN_RESUME_DURATION_SECONDS = 300

    fun onStop(previous: PlayState?, positionTicks: Long, runtimeTicks: Long?, nowMs: Long): PlayState {
        var played = previous?.played ?: false
        var position = positionTicks
        if (runtimeTicks == null || runtimeTicks <= 0) {
            played = true
            position = 0
        } else if (position > 0) {
            val pct = position * 100.0 / runtimeTicks
            when {
                pct < MIN_RESUME_PCT -> position = 0
                pct > MAX_RESUME_PCT || position >= runtimeTicks - TICKS_PER_SECOND -> {
                    position = 0
                    played = true
                }
                runtimeTicks / TICKS_PER_SECOND < MIN_RESUME_DURATION_SECONDS -> {
                    position = 0
                    played = true
                }
            }
        }
        return PlayState(position, played, nowMs)
    }
}

/** Newer LastPlayedDate wins. A server state without a date never beats a local play. */
fun shouldPush(local: PlayState, server: PlayState?): Boolean {
    val serverMs = server?.lastPlayedMs ?: return true
    val localMs = local.lastPlayedMs ?: return false
    return localMs >= serverMs
}

/**
 * What a stop records when the player sat still since its last report (paused, no seek): the unsynced [pending]
 * state with the stop's rules applied, keeping its date. Dated now, the stop would beat progress made on another
 * device while this player sat paused. Null when nothing is pending, because the server already has that report.
 */
fun idleStop(pending: PlayState?, positionTicks: Long, runtimeTicks: Long?): PlayState? {
    if (pending?.lastPlayedMs == null) return pending
    return ResumeRules.onStop(pending, positionTicks, runtimeTicks, pending.lastPlayedMs)
}

/**
 * How far before its resume point playback may start, to begin at a keyframe. Showing the exact position means fetching
 * and decoding the video from that keyframe on anyway. Where the last keyframe is further back, the start is exact.
 */
const val MAX_EARLY_START_MS = 10_000L

/**
 * The position to report. While playback that started at a keyframe has not reached [startTicks] yet, that is
 * [startTicks]: otherwise opening an item and leaving at once would move its resume point back by up to
 * [MAX_EARLY_START_MS] each time.
 *
 * Otherwise it is [positionTicks], unless in the first [GUARD_MS] after starting, with
 * no seek, it would move the resume point back below the resume minimum. A viewer never does that.
 * A player that reports before it has loaded does, as does a restored "start over", and then the
 * series would restart from the beginning.
 */
object ResumeGuard {
    const val GUARD_MS = 30_000L

    fun position(startTicks: Long, positionTicks: Long, runtimeTicks: Long?, sinceStartMs: Long, seeked: Boolean): Long {
        if (seeked) return positionTicks
        val earliestTicks = startTicks - MAX_EARLY_START_MS * TICKS_PER_MS
        // Not limited to GUARD_MS: on a slow connection or at a low speed it can take longer to get there.
        if (positionTicks in earliestTicks..startTicks) return startTicks
        if (runtimeTicks == null || runtimeTicks <= 0 || sinceStartMs > GUARD_MS) return positionTicks
        val min = runtimeTicks * ResumeRules.MIN_RESUME_PCT / 100
        return if (startTicks > min && positionTicks < min) startTicks else positionTicks
    }
}
