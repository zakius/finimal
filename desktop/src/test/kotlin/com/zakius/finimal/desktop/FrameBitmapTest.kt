package com.zakius.finimal.desktop

import com.sun.jna.Pointer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Image

class FrameBitmapTest {
    private fun Bitmap.write(value: Int) {
        peekPixels()!!.use { Pointer(it.addr).setMemory(0, rowBytes.toLong() * height, value.toByte()) }
        notifyPixelsChanged()
    }

    @Test fun aReusedBitmapDrawsItsNewFrameWithoutACopy() {
        val bitmap = frameBitmap(64, 36)
        var lastId = 0
        for (value in listOf(0x10, 0x20, 0x30)) {
            bitmap.write(value)
            // What Compose does to draw a bitmap.
            Image.makeFromBitmap(bitmap).use { image ->
                val shared = image.peekPixels()!!.use { it.addr } == bitmap.peekPixels()!!.use { it.addr }
                assertEquals(true, shared, "Skia copied the frame")
                assertEquals(value, Bitmap.makeFromImage(image).getColor(1, 1) and 0xff)
            }
            // Skia's texture cache goes by this id, so the same one would show the old frame.
            assertNotEquals(lastId, bitmap.generationId)
            lastId = bitmap.generationId
        }
        bitmap.close()
    }
}
