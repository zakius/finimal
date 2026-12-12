package com.zakius.finimal.desktop

import com.zakius.finimal.KeyValueStore
import com.zakius.finimal.Prefs
import com.zakius.finimal.Screen
import com.zakius.finimal.SubtitleChoice
import com.zakius.finimal.opensDownloadsOver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccountsTest {
    private class Store(val m: MutableMap<String, Any?> = mutableMapOf()) : KeyValueStore {
        override fun get(key: String) = m[key]
        override fun keys() = m.keys.toSet()
        override fun edit(block: MutableMap<String, Any?>.() -> Unit) {
            val changes = mutableMapOf<String, Any?>().apply(block)
            changes.forEach { (k, v) -> if (v == null) m.remove(k) else m[k] = v }
        }
    }

    @Test fun aSingleLoginBecomesTheFirstAccountWithItsSettings() {
        val store = Store(mutableMapOf("baseUrl" to "https://s", "token" to "t", "userId" to "a", "maxHeight" to 720L, "sub.series" to "eng"))
        val p = Prefs(store)
        assertEquals(listOf("a"), p.accounts().map { it.userId })
        assertEquals(720, p.maxHeight)
        assertEquals(SubtitleChoice.Language("eng"), p.subtitle("series"))
        assertNull(store["maxHeight"])
    }

    @Test fun settingsFollowTheAccount() {
        val p = Prefs(Store())
        p.login("https://s", "ta", "a", "Ann")
        p.maxHeight = 720
        p.setTracks("series", "jpn", SubtitleChoice.Language("eng"))
        p.login("https://s", "tb", "b", "Bob")
        assertEquals(0, p.maxHeight)
        assertNull(p.subtitle("series"))
        p.switchTo(p.accounts().first { it.userId == "a" })
        assertEquals(720, p.maxHeight)
        assertEquals(SubtitleChoice.Language("eng"), p.subtitle("series"))
        assertEquals("ta", p.token)
    }

    @Test fun pinGuardsTheAccount() {
        val p = Prefs(Store())
        p.login("https://s", "ta", "a", "Ann")
        p.setPin("a", "1234")
        val a = p.accounts().single()
        assertTrue(p.pinMatches(a, "1234"))
        assertFalse(p.pinMatches(a, "4321"))
        assertFalse("1234" in a.pin!!)
        p.login("https://s", "ta2", "a", "Ann")
        assertTrue(p.pinMatches(p.accounts().single(), "1234"), "logging in again keeps the PIN")
    }

    @Test fun anEndedSessionKeepsTheAccountAndItsPin() {
        val p = Prefs(Store())
        p.login("https://s", "ta", "a", "Ann")
        p.setPin("a", "1234")
        p.endSession()
        assertFalse(p.loggedIn)
        p.login("https://s", "ta2", "a", "Ann")
        assertTrue(p.pinMatches(p.accounts().single(), "1234"))
        assertFalse(p.pinMatches(p.accounts().single(), "0000"))
    }

    @Test fun anotherServerStartsOverAndLogoutRemovesOnlyTheCurrent() {
        val p = Prefs(Store())
        p.login("https://s", "ta", "a", "Ann")
        p.login("https://s", "tb", "b", "Bob")
        p.logout()
        assertEquals(listOf("a"), p.accounts().map { it.userId })
        assertFalse(p.loggedIn)
        p.login("https://other", "tc", "c", "Cy")
        assertEquals(listOf("c"), p.accounts().map { it.userId })
    }

    @Test fun theDownloadNotificationNeverOpensOverWhosWatching() {
        assertFalse(opensDownloadsOver(listOf(Screen.Accounts)))
        assertFalse(opensDownloadsOver(listOf(Screen.Accounts, Screen.ResetPin("b"))))
        assertTrue(opensDownloadsOver(listOf(Screen.Libraries, Screen.Accounts)))
        assertTrue(opensDownloadsOver(listOf(Screen.Libraries, Screen.Play("x"))))
        assertFalse(opensDownloadsOver(listOf(Screen.Libraries, Screen.Downloads)))
    }

    @Test fun coldAccountsPreserveEscapedNamesAndSavedPins() {
        val store = Store()
        val prefs = Prefs(store)
        prefs.login("test", "token", "a", "Zoë \"A\"")
        prefs.setPin("a", "4321")
        val restored = Prefs(store)
        val account = restored.accounts().single()
        assertEquals("Zoë \"A\"", account.name)
        assertTrue(restored.pinMatches(account, "4321"))
    }
}
