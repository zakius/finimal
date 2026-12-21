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
 * Works in short slices, each its own event on the UI thread, so input and the next frame never wait for more than one.
 */
internal object ListPrefetch : PlatformPrefetchScheduler {
    private const val SLICE_NS = 2_000_000L
    private val urgent = ArrayDeque<PlatformPrefetchRequest>()
    private val later = ArrayDeque<PlatformPrefetchRequest>()
    private var posted = false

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
        val end = System.nanoTime() + SLICE_NS
        val scope = object : PlatformPrefetchRequestScope {
            override fun availableTimeNanos() = (end - System.nanoTime()).coerceAtLeast(0)
        }
        while (scope.availableTimeNanos() > 0) {
            val queue = if (urgent.isNotEmpty()) urgent else later
            val request = queue.firstOrNull() ?: return
            // True means it ran out of time and wants another slice.
            if (with(request) { scope.execute() }) break
            queue.remove(request)
        }
        if (urgent.isNotEmpty() || later.isNotEmpty()) post()
    }
}
