@file:OptIn(InternalComposeUiApi::class)

package com.zakius.finimal.desktop

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.platform.PlatformPrefetchRequest
import androidx.compose.ui.platform.PlatformPrefetchRequestScope
import androidx.compose.ui.platform.PlatformPrefetchScheduler
import javax.swing.SwingUtilities

/**
 * Composes the rows a list is about to scroll to between frames. Compose's desktop scheduler does nothing (its Android one
 * does this), so each new row was composed in the frame that showed it: a dozen posters at once in a wide window.
 * Works in short slices, each its own event on the UI thread, so input and the next frame wait for one at most.
 */
internal object ListPrefetch : PlatformPrefetchScheduler {
    private const val SLICE_NS = 2_000_000L
    private const val MAX_SLICE_NS = 1_000_000_000L
    private val urgent = ArrayDeque<PlatformPrefetchRequest>()
    private val later = ArrayDeque<PlatformPrefetchRequest>()
    private var posted = false
    private var budget = SLICE_NS

    override fun scheduleHighPriorityPrefetch(request: PlatformPrefetchRequest) = schedule(urgent, request)
    override fun scheduleLowPriorityPrefetch(request: PlatformPrefetchRequest) = schedule(later, request)

    private fun schedule(queue: ArrayDeque<PlatformPrefetchRequest>, request: PlatformPrefetchRequest) {
        queue.addLast(request)
        post()
    }

    private fun post() {
        if (posted) return
        posted = true
        SwingUtilities.invokeLater(::runSlice)
    }

    private fun runSlice() {
        posted = false
        val end = System.nanoTime() + budget
        val scope = object : PlatformPrefetchRequestScope {
            override fun availableTimeNanos() = (end - System.nanoTime()).coerceAtLeast(0)
        }
        while (scope.availableTimeNanos() > 0) {
            val queue = if (urgent.isNotEmpty()) urgent else later
            val request = queue.firstOrNull() ?: return
            // True means it wants another slice. Compose skips a step whose average cost is over the time offered, so
            // offering the same again would never finish.
            if (with(request) { scope.execute() }) {
                budget = (budget * 2).coerceAtMost(MAX_SLICE_NS)
                break
            }
            queue.remove(request)
            if (budget > SLICE_NS) {
                budget = SLICE_NS
                break
            }
        }
        if (urgent.isNotEmpty() || later.isNotEmpty()) post()
    }
}
