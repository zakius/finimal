package com.zakius.finimal

import finimal.core.catching
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * A login kept on this device. [pin] is "salt:hash" (see [Prefs.pinHash]). The PIN is only a household lock,
 * not security, because the token is stored right beside it.
 */
@Serializable
data class Account(val userId: String, val name: String, val token: String, val pin: String? = null)

class Prefs(private val p: KeyValueStore) {
    var baseUrl by string("baseUrl")
    var token by string("token")
    var userId by string("userId")
    /** Server clock minus device clock, from the last response; see [Server.now]. */
    var clockOffsetMs by long("clockOffsetMs")

    @Volatile private var accountsCache: List<Account>? = null

    /** The accounts on [baseUrl]; only one server is kept at a time. The current account is [userId], with its token in [token]. */
    fun accounts(): List<Account> {
        accountsCache?.let { return it }
        val saved = p["accounts"] as String?
        if (saved == null) {
            accountsCache = emptyList()
            return emptyList()
        }
        val parsed = catching { parseAccountsFast(saved) ?: json.decodeFromString<List<Account>>(saved) }.getOrNull().orEmpty()
        accountsCache = parsed
        return parsed
    }

    val accountCount: Int
        get() {
            val saved = (p["accountCount"] as Number?)?.toInt()
            if (saved != null) return saved
            val count = accounts().size
            p.edit { put("accountCount", count) }
            return count
        }

    /** Display name of the current account, or null if none is logged in; avoids JSON parsing on cold start. */
    fun currentUserName(): String? {
        val uid = userId ?: return null
        val saved = p["userName"] as String?
        if (saved != null) return saved
        val found = accounts().firstOrNull { it.userId == uid }?.name ?: return null
        p.edit { put("userName", found) }
        return found
    }

    /**
     * Adds or refreshes [user]'s account and makes it current in one write, so a kill in between can't leave a token
     * without its user. Logging in to a different server replaces every account.
     */
    fun login(url: String, token: String, user: String, name: String) {
        val current = accounts()
        val kept = if (url == baseUrl) current.filter { it.userId != user } else emptyList()
        val pin = current.firstOrNull { it.userId == user && url == baseUrl }?.pin
        val updated = kept + Account(user, name, token, pin)
        accountsCache = updated
        p.edit {
            put("baseUrl", url)
            put("token", token)
            put("userId", user)
            put("userName", name)
            put("accountCount", updated.size)
            put("accounts", json.encodeToString(updated))
        }
    }

    fun switchTo(a: Account) = p.edit {
        put("token", a.token)
        put("userId", a.userId)
        put("userName", a.name)
    }

    fun setPin(userId: String, pin: String?) = update(userId) { account ->
        val hash = if (pin == null) null else pinHash(pin)
        account.copy(pin = hash)
    }
    /** Fills in the name of an account migrated from before names were stored (see init). */
    fun setName(userId: String, name: String) {
        update(userId) { it.copy(name = name) }
        if (userId == this.userId) p.edit { put("userName", name) }
    }
    private fun update(userId: String, change: (Account) -> Account) {
        val updated = accounts().map { account -> if (account.userId == userId) change(account) else account }
        accountsCache = updated
        p.edit {
            put("accountCount", updated.size)
            put("accounts", json.encodeToString(updated))
        }
    }

    fun pinMatches(a: Account, pin: String): Boolean {
        if (a.pin == null) return true
        val salt = a.pin.substringBefore(':')
        return pinHash(pin, salt) == a.pin
    }

    var bufferOnMetered by bool("bufferOnMetered", false)
    var downloadOnMetered by bool("downloadOnMetered", false)
    var cacheLimitGb by int("cacheLimitGb", 5)
    var brightnessOnLeft by bool("brightnessOnLeft", true)
    var gestureLevels by bool("gestureLevels", true)
    var gestureSeek by bool("gestureSeek", true)
    var gestureDoubleTap by bool("gestureDoubleTap", true)
    var gestureHold by bool("gestureHold", true)
    var gesturePinch by bool("gesturePinch", true)
    var gestureFullscreen by bool("gestureFullscreen", true)
    var doubleTapSeconds by userInt("doubleTapSeconds", 10)
    var subtitleScale by userInt("subtitleScale", 100)
    /** Applied only while a wireless output is connected; see [AudioDelay]. */
    var audioDelayMs by int("audioDelayMs", 0)
    /** The user dismissed the desktop player's note about H.264 without a full decoder. */
    var slowH264Known by bool("slowH264Known", false)
    var storageIndex by int("storageIndex", 0)
    /** 0 picks by device ([Platform.autoTv]), 1 forces touch, 2 forces TV. */
    var interfaceMode by int("interfaceMode", 0)

    /** Direct play limits; see [finimal.core.playsDirectly]. 0 is Auto. */
    var maxHeight by userInt("maxHeight", 0)
    /** Index into [finimal.core.DirectPlayLimits.Codecs]. */
    var codecs by int("codecs", 0)

    /** Lowest decoder load, in pixels a second, at which the user chose a transcode for choppy [codec] playback. */
    fun learnedPixelRate(codec: String): Long? {
        val rate = (p["learnedRate.$codec"] as Number?)?.toLong()
        if (rate == null || rate <= 0) return null
        return rate
    }
    fun learnChoppy(codec: String, pixelRate: Long) {
        val learned = learnedPixelRate(codec) ?: Long.MAX_VALUE
        if (pixelRate < learned) p.edit { put("learnedRate.$codec", pixelRate) }
    }
    fun learnedCodecs() = p.keys().mapNotNull { key ->
        if (key.startsWith("learnedRate.")) key.substring("learnedRate.".length) else null
    }
    fun forgetLearned() = p.edit {
        for (codec in learnedCodecs()) put("learnedRate.$codec", null)
    }

    /** 0 means "keep next N" is off for the series. */
    fun keepNext(seriesId: String) = (p[u("keepNext.$seriesId")] as Number?)?.toInt() ?: 0
    fun setKeepNext(seriesId: String, n: Int) = p.edit { put(u("keepNext.$seriesId"), n) }
    fun keepNextSeries(): Map<String, Int> {
        val prefix = u("keepNext.")
        val series = mutableMapOf<String, Int>()
        for (key in p.keys()) {
            if (!key.startsWith(prefix)) continue
            val count = (p[key] as Number?)?.toInt() ?: continue
            if (count > 0) series[key.substring(prefix.length)] = count
        }
        return series
    }

    /** Per-series track choice. Subtitles are stored as a language code, or "" for off. */
    fun audioLang(seriesId: String): String? = p[u("audio.$seriesId")] as String?
    fun subtitle(seriesId: String): SubtitleChoice? = when (val stored = p[u("sub.$seriesId")] as String?) {
        null -> null
        "" -> SubtitleChoice.Off
        else -> SubtitleChoice.Language(stored)
    }
    fun setTracks(seriesId: String, audio: String?, sub: SubtitleChoice?) = p.edit {
        put(u("audio.$seriesId"), audio)
        val stored = when (sub) {
            null -> null
            SubtitleChoice.Off -> ""
            is SubtitleChoice.Language -> sub.code.ifBlank { null }
        }
        put(u("sub.$seriesId"), stored)
    }

    /** Per-library sort and unplayed filter, kept per account. */
    fun librarySort(id: String): Sort {
        val name = p[u("librarySort.$id")] as String?
        return Sort.entries.firstOrNull { it.name == name } ?: Sort.NAME
    }
    fun setLibrarySort(id: String, sort: Sort) = p.edit { put(u("librarySort.$id"), sort.name) }
    fun libraryUnplayed(id: String): Boolean = p[u("libraryUnplayed.$id")] as Boolean? ?: false
    fun setLibraryUnplayed(id: String, unplayed: Boolean) = p.edit { put(u("libraryUnplayed.$id"), unplayed) }

    val loggedIn get() = token != null

    /** Removes the current account; its unsynced progress and settings stay for when it logs in again. */
    fun logout() {
        val remaining = accounts().filter { it.userId != userId }
        accountsCache = remaining
        p.edit {
            put("accounts", json.encodeToString(remaining))
            put("accountCount", remaining.size)
            put("token", null)
            put("userId", null)
            put("userName", null)
        }
    }

    /** The server ended the session: logged out, the account and its PIN kept for logging in again. */
    fun endSession() = p.edit {
        put("token", null)
        put("userId", null)
        put("userName", null)
    }

    private fun u(key: String) = "$userId/$key"

    init {
        val user = userId
        val token = token
        if (p["accounts"] == null && user != null && token != null) {
            val moved = p.keys()
                .filter { key -> key in USER_KEYS || USER_PREFIXES.any { prefix -> key.startsWith(prefix) } }
                .associateWith { key -> p[key] }
            val migrated = listOf(Account(user, "", token))
            accountsCache = migrated
            p.edit {
                put("accounts", json.encodeToString(migrated))
                put("accountCount", 1)
                put("userName", "")
                for ((key, value) in moved) {
                    put("$user/$key", value)
                    put(key, null)
                }
            }
        }
    }

    private fun userInt(key: String, default: Int) = object : kotlin.properties.ReadWriteProperty<Any, Int> {
        override fun getValue(thisRef: Any, property: kotlin.reflect.KProperty<*>) = (p[u(key)] as Number?)?.toInt() ?: default
        override fun setValue(thisRef: Any, property: kotlin.reflect.KProperty<*>, value: Int) =
            p.edit { put(u(key), value) }
    }

    private fun string(key: String) = object : kotlin.properties.ReadWriteProperty<Any, String?> {
        override fun getValue(thisRef: Any, property: kotlin.reflect.KProperty<*>) = p[key] as String?
        override fun setValue(thisRef: Any, property: kotlin.reflect.KProperty<*>, value: String?) =
            p.edit { put(key, value) }
    }

    private fun bool(key: String, default: Boolean) = object : kotlin.properties.ReadWriteProperty<Any, Boolean> {
        override fun getValue(thisRef: Any, property: kotlin.reflect.KProperty<*>) = p[key] as Boolean? ?: default
        override fun setValue(thisRef: Any, property: kotlin.reflect.KProperty<*>, value: Boolean) =
            p.edit { put(key, value) }
    }

    private fun long(key: String) = object : kotlin.properties.ReadWriteProperty<Any, Long> {
        override fun getValue(thisRef: Any, property: kotlin.reflect.KProperty<*>) = (p[key] as Number?)?.toLong() ?: 0
        override fun setValue(thisRef: Any, property: kotlin.reflect.KProperty<*>, value: Long) =
            p.edit { put(key, value) }
    }

    private fun int(key: String, default: Int) = object : kotlin.properties.ReadWriteProperty<Any, Int> {
        override fun getValue(thisRef: Any, property: kotlin.reflect.KProperty<*>) = (p[key] as Number?)?.toInt() ?: default
        override fun setValue(thisRef: Any, property: kotlin.reflect.KProperty<*>, value: Int) =
            p.edit { put(key, value) }
    }

    private companion object {
        val json by lazy { Json { ignoreUnknownKeys = true } }
        val USER_KEYS = setOf("maxHeight", "subtitleScale", "doubleTapSeconds")
        val USER_PREFIXES = listOf("keepNext.", "audio.", "sub.")

        fun pinHash(pin: String, salt: String = App.hexPrefix(ByteArray(16).also { SecureRandom().nextBytes(it) })): String {
            val digest = MessageDigest.getInstance("SHA-256").digest("$salt:$pin".toByteArray())
            return salt + ":" + App.hexPrefix(digest)
        }

        /** Parses the flat JSON array of [Account] objects without loading `kotlinx.serialization` on cold start. */
        private fun parseAccountsFast(s: String): List<Account>? {
            var i = 0
            val n = s.length
            fun ws() { while (i < n && (s[i] == ' ' || s[i] == '\t' || s[i] == '\n' || s[i] == '\r')) i++ }
            fun str(): String? {
                if (i >= n || s[i] != '"') return null
                i++
                val sb = StringBuilder()
                while (i < n) {
                    val c = s[i++]
                    if (c == '"') return sb.toString()
                    if (c == '\\') {
                        if (i >= n) return null
                        when (val e = s[i++]) {
                            '"', '\\', '/' -> sb.append(e)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (i + 4 > n) return null
                                val code = s.substring(i, i + 4).toIntOrNull(16) ?: return null
                                sb.append(code.toChar())
                                i += 4
                            }
                            else -> return null
                        }
                    } else sb.append(c)
                }
                return null
            }
            ws()
            if (i >= n || s[i++] != '[') return null
            val list = ArrayList<Account>(4)
            ws()
            if (i < n && s[i] == ']') return list
            while (i < n) {
                ws()
                if (i >= n || s[i++] != '{') return null
                var userId: String? = null
                var name: String? = null
                var token: String? = null
                var pin: String? = null
                ws()
                if (i < n && s[i] != '}') {
                    while (true) {
                        ws()
                        val key = str() ?: return null
                        ws()
                        if (i >= n || s[i++] != ':') return null
                        ws()
                        val value: String? = if (i < n && s[i] == '"') {
                            str() ?: return null
                        } else if (s.startsWith("null", i)) {
                            i += 4
                            null
                        } else {
                            return null
                        }
                        when (key) {
                            "userId" -> userId = value
                            "name" -> name = value
                            "token" -> token = value
                            "pin" -> pin = value
                        }
                        ws()
                        if (i < n && s[i] == ',') { i++; continue }
                        if (i < n && s[i] == '}') { i++; break }
                        return null
                    }
                } else if (i < n) {
                    i++
                }
                if (userId == null || name == null || token == null) return null
                list.add(Account(userId, name, token, pin))
                ws()
                if (i < n && s[i] == ',') { i++; continue }
                if (i < n && s[i] == ']') return list
                return null
            }
            return null
        }
    }
}
