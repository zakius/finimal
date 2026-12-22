package com.zakius.finimal.desktop

import com.zakius.finimal.JsonFileStore
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class SettingsFileTest {
    // The shutdown hook flushes while the background writer may still be writing.
    @Test fun anEditIsOnDiskOnceFlushReturns() {
        val dir = Files.createTempDirectory("settings").toFile()
        val file = File(dir, "settings.json")
        val store = JsonFileStore(file)
        store.edit { put("padding", "x".repeat(200_000)) }
        repeat(200) { i ->
            store.edit { put("count", i) }
            // Lets the writer take the change first in some rounds.
            if (i % 2 == 0) Thread.sleep(0, 200_000)
            store.flush()
            assertEquals(i.toLong(), JsonFileStore(file)["count"], "round $i")
        }
        dir.deleteRecursively()
    }
}
