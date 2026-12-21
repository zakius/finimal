@file:OptIn(InternalComposeUiApi::class)

package com.zakius.finimal.desktop

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.platform.PlatformPrefetchRequest
import androidx.compose.ui.platform.PlatformPrefetchRequestScope
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertTrue

class ListPrefetchTest {
    @Test fun workLongerThanASliceStillFinishes() {
        val done = CountDownLatch(1)
        // Like Compose's own requests, it doesn't start a step unless the time offered covers its average cost.
        val request = object : PlatformPrefetchRequest {
            override fun PlatformPrefetchRequestScope.execute(): Boolean {
                if (availableTimeNanos() < 30_000_000) return true
                done.countDown()
                return false
            }
        }
        SwingUtilities.invokeLater { ListPrefetch.scheduleLowPriorityPrefetch(request) }
        assertTrue(done.await(5, TimeUnit.SECONDS))
    }
}
