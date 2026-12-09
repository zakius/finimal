package com.zakius.finimal.desktop

import com.zakius.finimal.App
import com.zakius.finimal.JsonFileStore
import com.zakius.finimal.Prefs
import java.io.File
import java.security.MessageDigest
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FastStartUnitTest {
    @Test fun sha1MatchesJcaMessageDigest() {
        val inputs = listOf(
            "",
            "abc",
            "http://localhost:8097\u000012345678-1234-1234-1234-123456789abc",
            "a".repeat(55),
            "a".repeat(56),
            "a".repeat(64),
            "zażółć gęślą jaźń \uD83C\uDFAC",
        )
        for (input in inputs) {
            val expected = MessageDigest.getInstance("SHA-1")
                .digest(input.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            assertEquals(expected, App.sha1Hex(input), "mismatch for length ${input.length}")
        }
    }

    @Test fun parseXftDpiHandlesStandardResources() {
        val res = """
            *customization: -color
            Xft.antialias: 1
            Xft.dpi:	192
            Xft.hinting: 1
        """.trimIndent()
        assertEquals(192.0, LinuxEnv.parseXftDpi(res))
        assertEquals(144.5, LinuxEnv.parseXftDpi("Xft.dpi: 144.5\n"))
        assertNull(LinuxEnv.parseXftDpi("Xft.antialias: 1\n"))
    }

    @Test fun jsonFileStoreRoundTripsAllTypesAndEscapes() {
        val dir = createTempDirectory("finimal-store-test").toFile()
        try {
            val file = File(dir, "settings.json")
            val store = JsonFileStore(file)
            store.edit {
                put("baseUrl", "http://localhost:8097")
                put("escaped", "line1\nline2\t\"quoted\"\\slash\u0001")
                put("flag", true)
                put("flagFalse", false)
                put("count", 42)
                put("neg", -1234567890123L)
            }
            // Wait for background writer to flush
            val deadline = System.currentTimeMillis() + 5_000
            while (!file.exists() && System.currentTimeMillis() < deadline) Thread.sleep(10)
            Thread.sleep(50)

            val reloaded = JsonFileStore(file)
            assertEquals("http://localhost:8097", reloaded["baseUrl"])
            assertEquals("line1\nline2\t\"quoted\"\\slash\u0001", reloaded["escaped"])
            assertEquals(true, reloaded["flag"])
            assertEquals(false, reloaded["flagFalse"])
            assertEquals(42L, reloaded["count"])
            assertEquals(-1234567890123L, reloaded["neg"])
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun prefsAccountsFastParserHandlesEscapesAndPins() {
        val dir = createTempDirectory("finimal-prefs-test").toFile()
        try {
            val file = File(dir, "settings.json")
            file.writeText(
                """{"baseUrl":"http://localhost:8097","token":"tok\"1","userId":"u1","accounts":"[{\"userId\":\"u1\",\"name\":\"A \\\"B\\\"\",\"token\":\"tok\\\"1\",\"pin\":\"salt:hash\"},{\"userId\":\"u2\",\"name\":\"Bob\",\"token\":\"t2\",\"pin\":null}]"}"""
            )
            val prefs = Prefs(JsonFileStore(file))
            val accounts = prefs.accounts()
            assertEquals(2, accounts.size)
            assertEquals("u1", accounts[0].userId)
            assertEquals("A \"B\"", accounts[0].name)
            assertEquals("tok\"1", accounts[0].token)
            assertEquals("salt:hash", accounts[0].pin)
            assertEquals("u2", accounts[1].userId)
            assertEquals("Bob", accounts[1].name)
            assertNull(accounts[1].pin)
        } finally {
            dir.deleteRecursively()
        }
    }
}
